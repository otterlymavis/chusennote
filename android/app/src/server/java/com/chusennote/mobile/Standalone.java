package com.chusennote.mobile;

import android.content.Context;

/**
 * The server app has no on-device backend: every request goes to the server.
 * The "local" flavor's Standalone answers requests on the phone instead.
 */
final class Standalone {
    private Standalone() {}

    static LocalRequests backend(Context context) {
        return null;
    }

    static boolean needsCheck(Context context) {
        return false;
    }

    static String[] searchProviders() {
        return new String[0];
    }

    static String[] searchProviderNames() {
        return new String[0];
    }

    static String searchProvider(Context context) {
        return "";
    }

    static void setSearchProvider(Context context, String provider) {}

    static String searchAPIKey(Context context) {
        return "";
    }

    static void setSearchAPIKey(Context context, String key) {}

    static String searchStatus(Context context) {
        return "";
    }
}
