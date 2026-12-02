package com.nace.automation;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Lets NACE use mobile data when the Wi-Fi cannot reach the exchange, and go back to Wi-Fi when
 * it can again. Only this app moves to mobile data; the rest of the phone keeps its normal network.
 * All callbacks run on the service handler.
 */
final class NetworkRoute implements AutoCloseable {
    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int READ_TIMEOUT_MS = 6000;
    /** How long to wait for Android to bring up mobile data. */
    private static final long MOBILE_REQUEST_TIMEOUT_MS = 15000;

    private final Context context;
    private final ConnectivityManager connectivity;
    private final Handler handler;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable onMobileLost;
    private ConnectivityManager.NetworkCallback mobileCallback;
    private Network mobile;
    private boolean usingMobile;
    private boolean closed;

    NetworkRoute(Context context, Handler handler, Runnable onMobileLost) {
        this.context = context;
        this.connectivity = context.getSystemService(ConnectivityManager.class);
        this.handler = handler;
        this.onMobileLost = onMobileLost;
    }

    boolean usingMobile() {
        return usingMobile;
    }

    /** The network the phone uses by default (normally Wi-Fi when connected). */
    Network defaultNetwork() {
        return connectivity == null ? null : connectivity.getActiveNetwork();
    }

    boolean defaultIsWifi() {
        Network network = defaultNetwork();
        NetworkCapabilities capabilities = network == null ? null : connectivity.getNetworkCapabilities(network);
        return capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    /** The network this app uses right now: mobile data while switched, otherwise the default. */
    static Network appNetwork(ConnectivityManager connectivity) {
        if (connectivity == null) return null;
        Network bound = connectivity.getBoundNetworkForProcess();
        return bound != null ? bound : connectivity.getActiveNetwork();
    }

    /**
     * Brings up mobile data (if the phone has it turned on) and tests whether it reaches NACE.
     * Reports false when there is no mobile data or NACE cannot be reached over it either.
     */
    void testMobile(String naceOrigin, Consumer<Boolean> done) {
        if (closed || connectivity == null) {
            done.accept(false);
            return;
        }
        if (mobile != null) {
            reachesNace(mobile, naceOrigin, done);
            return;
        }
        releaseMobileRequest();
        boolean[] answered = {false};
        Runnable timeout = () -> {
            if (answered[0]) return;
            answered[0] = true;
            DiagnosticLog.log(context, "network", "mobile data did not come up (is it turned on?)");
            if (!usingMobile) releaseMobileRequest();
            done.accept(false);
        };
        mobileCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                handler.post(() -> {
                    if (closed) return;
                    mobile = network;
                    if (answered[0]) return;
                    answered[0] = true;
                    handler.removeCallbacks(timeout);
                    reachesNace(network, naceOrigin, done);
                });
            }

            @Override public void onLost(Network network) {
                handler.post(() -> {
                    if (!network.equals(mobile)) return;
                    mobile = null;
                    if (usingMobile) {
                        DiagnosticLog.log(context, "network", "mobile data was lost, back to the normal network");
                        useDefault();
                        onMobileLost.run();
                    }
                });
            }
        };
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        try {
            connectivity.requestNetwork(request, mobileCallback);
            handler.postDelayed(timeout, MOBILE_REQUEST_TIMEOUT_MS);
        } catch (RuntimeException error) {
            mobileCallback = null;
            DiagnosticLog.log(context, "network", "could not request mobile data: " + error);
            answered[0] = true;
            done.accept(false);
        }
    }

    /** Moves this app to the mobile network found by {@link #testMobile}. */
    boolean useMobile() {
        if (closed || mobile == null || connectivity == null) return false;
        usingMobile = connectivity.bindProcessToNetwork(mobile);
        return usingMobile;
    }

    /** Back to the phone's normal network; mobile data is released. */
    void useDefault() {
        if (connectivity != null && usingMobile) connectivity.bindProcessToNetwork(null);
        usingMobile = false;
        releaseMobileRequest();
    }

    /** Tests whether NACE answers over the given network (any HTTP answer counts). */
    void reachesNace(Network network, String naceOrigin, Consumer<Boolean> done) {
        if (closed || network == null) {
            done.accept(false);
            return;
        }
        try {
            worker.execute(() -> {
                boolean reachable = answers(network, naceOrigin);
                handler.post(() -> done.accept(reachable));
            });
        } catch (RuntimeException rejected) {
            done.accept(false);
        }
    }

    private static boolean answers(Network network, String origin) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) network.openConnection(new URL(origin + "/"));
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestMethod("HEAD");
            return connection.getResponseCode() > 0;
        } catch (IOException | RuntimeException failure) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void releaseMobileRequest() {
        if (mobileCallback != null && connectivity != null) {
            try {
                connectivity.unregisterNetworkCallback(mobileCallback);
            } catch (RuntimeException ignored) {
                // Already unregistered.
            }
        }
        mobileCallback = null;
        mobile = null;
    }

    @Override public void close() {
        useDefault();
        closed = true;
        worker.shutdownNow();
    }
}
