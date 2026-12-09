import java.awt.Component;
import java.awt.Desktop;
import java.awt.FlowLayout;
import java.awt.KeyboardFocusManager;
import java.awt.Window;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;

/**
 * The witness of the focus probe: one process, two windows A and B with distinct titles and an
 * empty text field each. It never types and never clicks. It does three things, each on request,
 * through files in the directory given as first argument:
 *
 * <ul>
 *   <li>at start it shows both windows and writes {@code witness-ready.txt};</li>
 *   <li>on {@code arm-request} it empties both fields, brings A to the front with the caret in its
 *       field, and writes {@code armed.txt} once A really is the active window and its field owns
 *       the keyboard focus, or {@code arm-failed.txt} with the reason;</li>
 *   <li>on {@code verdict-request} it reads its two fields and writes {@code verdict.txt}.</li>
 * </ul>
 *
 * <p>The verdict only depends on what the two fields contain: PASS when B holds exactly the
 * expected text and A is still empty. Nothing the program under test reports takes part in it.
 *
 * <p>Environment: FOCUS_TITLE_A, FOCUS_TITLE_B, FOCUS_TEXT.
 * Exit code: 0 for PASS, 1 for FAIL, 2 when the witness itself could not run.
 */
public class FocusWitness {

  private static final long ARM_TIMEOUT_MS = 15_000;
  private static final long LIFETIME_MS = 10 * 60_000;

  private static Path dir;
  private static String titleA;
  private static String titleB;
  private static String expected;

  private static JFrame frameA;
  private static JFrame frameB;
  private static JTextField fieldA;
  private static JTextField fieldB;

  /** Null until an arm request was answered; then "armed" or the reason it failed. */
  private static volatile String armState = null;

  public static void main(String[] args) throws Exception {
    if (args.length < 1) {
      System.err.println("usage: java FocusWitness.java <exchange directory>");
      System.exit(2);
    }
    dir = Paths.get(args[0]).toAbsolutePath();
    Files.createDirectories(dir);
    titleA = env("FOCUS_TITLE_A", "OculiX-Focus-Probe-Alpha");
    titleB = env("FOCUS_TITLE_B", "OculiX-Focus-Probe-Bravo");
    expected = env("FOCUS_TEXT", "test-focus-B");

    try {
      SwingUtilities.invokeAndWait(FocusWitness::buildWindows);
    } catch (Exception e) {
      write("witness-failed.txt", List.of("REASON: the witness could not open its windows: " + e));
      System.exit(2);
    }
    write("witness-ready.txt", identity());
    log("ready: " + String.join(" | ", identity()));

    long end = System.currentTimeMillis() + LIFETIME_MS;
    while (System.currentTimeMillis() < end) {
      if (Files.exists(dir.resolve("arm-request"))) {
        Files.deleteIfExists(dir.resolve("arm-request"));
        arm();
      }
      if (Files.exists(dir.resolve("verdict-request"))) {
        System.exit(verdict());
      }
      Thread.sleep(100);
    }
    List<String> lines = new ArrayList<>();
    lines.add("VERDICT: FAIL");
    lines.add("REASON: the witness waited " + LIFETIME_MS / 60_000 + " minutes and no verdict was requested");
    lines.addAll(identity());
    write("verdict.txt", lines);
    System.exit(1);
  }

  private static String env(String name, String fallback) {
    String value = System.getenv(name);
    return value == null || value.isEmpty() ? fallback : value;
  }

  private static void buildWindows() {
    fieldA = new JTextField(30);
    fieldB = new JTextField(30);
    frameA = frame(titleA, fieldA, 80, 120);
    frameB = frame(titleB, fieldB, 80, 320);
    // B first, then A: A is the window on top when the probe starts.
    frameB.setVisible(true);
    frameA.setVisible(true);
  }

  private static JFrame frame(String title, JTextField field, int x, int y) {
    JFrame frame = new JFrame(title);
    frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
    frame.setLayout(new FlowLayout());
    frame.add(new JLabel(title));
    frame.add(field);
    frame.pack();
    frame.setLocation(x, y);
    return frame;
  }

  /** PID, titles and architecture: written in every file the witness produces. */
  private static List<String> identity() {
    List<String> lines = new ArrayList<>();
    lines.add("PID: " + ProcessHandle.current().pid());
    lines.add("TITLE_A: " + titleA);
    lines.add("TITLE_B: " + titleB);
    lines.add("EXPECTED_TEXT: " + expected);
    lines.add("OS_ARCH: " + System.getProperty("os.arch"));
    lines.add("OS: " + System.getProperty("os.name") + " " + System.getProperty("os.version"));
    lines.add("JAVA: " + System.getProperty("java.version"));
    return lines;
  }

  /** What the witness sees of its own windows, read on the event thread. */
  private static List<String> focusState() throws Exception {
    AtomicReference<List<String>> out = new AtomicReference<>();
    SwingUtilities.invokeAndWait(() -> {
      KeyboardFocusManager manager = KeyboardFocusManager.getCurrentKeyboardFocusManager();
      Window active = manager.getActiveWindow();
      Component owner = manager.getFocusOwner();
      List<String> lines = new ArrayList<>();
      lines.add("ACTIVE_WINDOW: " + (active == frameA ? "A" : active == frameB ? "B" : "none of the two"));
      lines.add("FOCUS_OWNER: " + (owner == fieldA ? "field of A" : owner == fieldB ? "field of B" : "none of the two"));
      lines.add("FIELD_A: [" + fieldA.getText() + "]");
      lines.add("FIELD_B: [" + fieldB.getText() + "]");
      out.set(lines);
    });
    return out.get();
  }

  private static boolean aHasTheKeyboard() throws Exception {
    AtomicReference<Boolean> ok = new AtomicReference<>(false);
    SwingUtilities.invokeAndWait(() -> ok.set(frameA.isActive() && fieldA.isFocusOwner()));
    return ok.get();
  }

  /** Empties both fields and puts A in front with the caret in its field, then says whether it worked. */
  private static void arm() throws Exception {
    Files.deleteIfExists(dir.resolve("armed.txt"));
    Files.deleteIfExists(dir.resolve("arm-failed.txt"));
    SwingUtilities.invokeAndWait(() -> {
      fieldA.setText("");
      fieldB.setText("");
      if (Desktop.isDesktopSupported()
          && Desktop.getDesktop().isSupported(Desktop.Action.APP_REQUEST_FOREGROUND)) {
        Desktop.getDesktop().requestForeground(true);
      }
      frameA.toFront();
      frameA.requestFocus();
      fieldA.requestFocusInWindow();
    });
    long deadline = System.currentTimeMillis() + ARM_TIMEOUT_MS;
    boolean established = false;
    while (System.currentTimeMillis() < deadline) {
      if (aHasTheKeyboard()) {
        established = true;
        break;
      }
      Thread.sleep(100);
    }
    List<String> lines = new ArrayList<>();
    if (established) {
      armState = "armed";
      lines.add("STATE: A is the active window and its field owns the keyboard focus");
    } else {
      armState = "A could not be brought to the front with the caret in its field within "
          + ARM_TIMEOUT_MS / 1000 + " s";
      lines.add("REASON: " + armState);
    }
    lines.addAll(identity());
    lines.addAll(focusState());
    write(established ? "armed.txt" : "arm-failed.txt", lines);
    log((established ? "armed: " : "arm failed: ") + String.join(" | ", focusState()));
  }

  /** Reads the two fields and writes the verdict. */
  private static int verdict() throws Exception {
    AtomicReference<String[]> texts = new AtomicReference<>();
    SwingUtilities.invokeAndWait(() -> texts.set(new String[] {fieldA.getText(), fieldB.getText()}));
    String a = texts.get()[0];
    String b = texts.get()[1];

    boolean pass = false;
    String reason;
    if (armState == null) {
      reason = "the initial state was never requested: the OculiX script did not reach the arming step";
    } else if (!"armed".equals(armState)) {
      reason = "the initial state could not be established: " + armState;
    } else if (b.equals(expected) && a.isEmpty()) {
      pass = true;
      reason = "B holds exactly the expected text and A is empty";
    } else if (!a.isEmpty()) {
      reason = "A received text: the keyboard went to A, not to B";
    } else if (b.isEmpty()) {
      reason = "no window received the text";
    } else {
      reason = "B holds something else than the expected text";
    }

    List<String> lines = new ArrayList<>();
    lines.add("VERDICT: " + (pass ? "PASS" : "FAIL"));
    lines.add("REASON: " + reason);
    lines.addAll(identity());
    lines.addAll(focusState());
    write("verdict.txt", lines);
    log("verdict: " + String.join(" | ", lines));
    return pass ? 0 : 1;
  }

  private static void write(String name, List<String> lines) throws IOException {
    Path part = dir.resolve(name + ".part");
    Files.write(part, lines, StandardCharsets.UTF_8);
    Files.move(part, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private static void log(String message) {
    System.out.println("[witness] " + message);
    System.out.flush();
  }
}
