import java.io.InputStream;

/**
 * Loaded beside the farm app with -javaagent. When BambuFarm.exe closes the app's standard input, this ends
 * the app the normal way, so it saves its queue and history. Windows has no other dependable way to ask a
 * program without a window to stop.
 */
public final class Stopper {

    public static void premain(final String args) {
        final InputStream in = System.in;
        final Thread t = new Thread(() -> {
            try {
                while (in.read() >= 0) {
                    // anything but the end of the stream is ignored
                }
            } catch (java.io.IOException ex) {
                // the launcher is gone, which means the same
            }
            System.exit(0);
        }, "bambufarm-stopper");
        t.setDaemon(true);
        t.start();
    }
}
