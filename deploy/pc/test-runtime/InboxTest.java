import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.Executors;

/** Runs without opening a listener or needing a mounted inbox. */
public final class InboxTest {
    private static final String A = "a+team@example.invalid";
    private static final String B = "b@example.invalid";
    private static final String TOKEN = "00000000-0000-4000-8000-000000000000." + "A".repeat(43);
    private static final String LOGIN = "BUYER\nLOGIN\n" + A + "\n12345678";
    private static final String STAFF = "MERCHANT\nSTAFF\n" + B + "\n" + TOKEN;
    private static final String RESET = "MERCHANT\nRESET\n" + A + "\n" + TOKEN;

    private static ByteArrayInputStream input(String body) {
        return new ByteArrayInputStream(body.getBytes(US_ASCII));
    }

    private static void check(boolean result) {
        if (!result) throw new AssertionError();
    }

    private static void post(Inbox inbox, String body, int expected) {
        check(inbox.receive("POST", "/deliver", input(body)) == expected);
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("pc-inbox-test-");
        try {
            Inbox inbox = new Inbox(root);
            check(A.equals(Inbox.recipient(input("A+team@example.invalid\r\n"))));
            for (String bad : new String[]{A + "\n" + B, A + ".test", "../" + A, A + "\n\n", ""}) {
                try {
                    Inbox.recipient(input(bad));
                    throw new AssertionError();
                } catch (IllegalArgumentException expected) {
                    // Never print a mailbox or message.
                }
                post(inbox, LOGIN.replace(A, bad), 400);
            }
            post(inbox, LOGIN + "\n", 400);
            post(inbox, LOGIN + "0".repeat(512), 400);
            post(inbox, STAFF.replace("MERCHANT", "BUYER"), 400);
            post(inbox, STAFF.replace(TOKEN, "12345678"), 400);
            check(inbox.take(A) == null);
            post(inbox, LOGIN, 204);
            post(inbox, STAFF, 204);
            post(inbox, RESET, 204);
            check(inbox.receive("GET", "/deliver", input("")) == 405);
            check(inbox.receive("POST", "/deliver?take", input(LOGIN)) == 404);
            check(inbox.receive("POST", "/take", input(A)) == 404);
            check(Arrays.equals(inbox.take(B), STAFF.getBytes(US_ASCII)));
            check(inbox.take(B) == null);
            check(Arrays.equals(inbox.take(A), LOGIN.getBytes(US_ASCII)));
            check(Arrays.equals(inbox.take(A), RESET.getBytes(US_ASCII)));
            check(inbox.take(A) == null);

            String invite = "PLATFORM\nINVITE\n" + A + "\n" + TOKEN;
            post(inbox, invite, 204);
            try (var workers = Executors.newFixedThreadPool(2)) {
                var first = workers.submit(() -> inbox.take(A));
                var second = workers.submit(() -> inbox.take(A));
                byte[] one = first.get(), two = second.get();
                check((one == null) != (two == null));
                check(Arrays.equals(one == null ? two : one, invite.getBytes(US_ASCII)));
            }
            check(inbox.take(A) == null);
            if (root.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Path target = Files.writeString(root.resolve("outside-queue"), LOGIN);
                Files.createSymbolicLink(root.resolve("0000000000000001"), target);
                try {
                    inbox.take(A);
                    throw new AssertionError();
                } catch (java.io.IOException expected) {
                    check(Files.exists(target));
                }
            }
        } finally {
            try (var entries = Files.list(root)) {
                for (Path entry : entries.toList()) Files.delete(entry);
            }
            Files.delete(root);
        }
    }
}
