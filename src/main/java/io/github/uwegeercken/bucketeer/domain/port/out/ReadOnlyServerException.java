package io.github.uwegeercken.bucketeer.domain.port.out;

/**
 * Thrown when a write (upload, move, delete) is attempted on a server that is configured
 * as read-only in Bucketeer - independent of the permissions of its access key.
 */
public class ReadOnlyServerException extends RuntimeException {

    private final String serverName;

    public ReadOnlyServerException(String serverName) {
        super(message(serverName));
        this.serverName = serverName;
    }

    public String serverName() {
        return serverName;
    }

    /** The user-facing error text, also used by the controllers' up-front checks. */
    public static String message(String serverName) {
        return "Server '" + serverName + "' is configured as read-only - upload, move and delete are not allowed.";
    }
}
