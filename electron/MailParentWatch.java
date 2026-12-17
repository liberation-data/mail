import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Optional;

/**
 * Runs the Mail service (org.liberationdata.mail.MainKt) for the desktop app, and stops it once the app has gone.
 *
 * The app passes its pid in MAIL_PARENT_PID. When that process exits, by quitting or by being killed, this JVM exits
 * too, so no Mail service is left writing the database with no app to show it. It is Fornax4j Studio's way
 * (FORNAX_STUDIO_PARENT_PID, watched by its backend), kept outside the service so the service itself needs no change.
 *
 * Packaged, it is compiled into parent-watch.jar (electron/build-service.sh); run from source, a JDK runs this file
 * as it is (so it has no package: a source file's package must match its folders). MAIL_MAIN_CLASS names another
 * main class, for a test.
 */
public final class MailParentWatch {
    private MailParentWatch() {}

    public static void main(String[] args) throws Throwable {
        String pid = System.getenv("MAIL_PARENT_PID");
        if (pid != null && !pid.isBlank()) {
            Optional<ProcessHandle> parent = ProcessHandle.of(Long.parseLong(pid.trim()));
            if (parent.isEmpty() || !parent.get().isAlive()) {
                System.err.println("The desktop app (pid " + pid.trim() + ") has gone already; not starting the Mail service");
                System.exit(3);
            }
            parent.get().onExit().thenRun(() -> {
                System.err.println("The desktop app (pid " + pid.trim() + ") has gone; stopping the Mail service");
                System.exit(0);
            });
        }
        String main = System.getenv().getOrDefault("MAIL_MAIN_CLASS", "org.liberationdata.mail.MainKt");
        Class<?> target = Class.forName(main, true, Thread.currentThread().getContextClassLoader());
        MethodHandles.publicLookup()
            .findStatic(target, "main", MethodType.methodType(void.class, String[].class))
            .invoke((Object) args);
    }
}
