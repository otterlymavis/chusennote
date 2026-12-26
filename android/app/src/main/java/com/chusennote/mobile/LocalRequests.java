package com.chusennote.mobile;

/**
 * Answers the app's /api requests on the device instead of over HTTP. Only
 * the standalone ("local") flavor provides one; see {@code Standalone}.
 */
public interface LocalRequests {
    /** Returns the JSON body, or throws {@link LocalHttpException} for an error status. Blocks. */
    String respond(String method, String path, String body) throws Exception;

    /** An error status from the local backend, with the message the server would send. */
    public final class LocalHttpException extends java.io.IOException {
        public final int statusCode;

        public LocalHttpException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
    }
}
