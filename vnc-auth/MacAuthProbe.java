import com.sikulix.vnc.VNCClient;

import javax.imageio.ImageIO;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * Logs in to the Screen Sharing server of the runner it runs on, through the headless
 * client of tigervnc-java-oculix, and says whether the server let it in.
 *
 * Arguments: user name ("" for none), password, PNG file to write on success.
 * Prints one "RESULT:" line; exit status 0 when the login is accepted, 1 when refused,
 * 2 when nothing happened within 60 s.
 */
public class MacAuthProbe {

  public static void main(String[] args) throws Exception {
    String user = args[0].isEmpty() ? null : args[0];
    String password = args[1];
    File png = new File(args[2]);

    Thread watchdog = new Thread(() -> {
      try {
        Thread.sleep(60_000);
      } catch (InterruptedException e) {
        return;
      }
      System.out.println("RESULT: TIMEOUT - no answer from the server within 60 s");
      System.exit(2);
    });
    watchdog.setDaemon(true);
    watchdog.start();

    VNCClient.onDebugging();
    System.out.println("Login as " + (user == null ? "(no user name)" : "'" + user + "'"));

    VNCClient client;
    try {
      client = VNCClient.connect("localhost", 5900, user, password, true);
    } catch (Throwable t) {
      System.out.println("RESULT: LOGIN REFUSED - " + t);
      System.exit(1);
      return;
    }
    Rectangle bounds = client.getBounds();
    System.out.println("RESULT: LOGIN ACCEPTED - screen " + bounds.width + "x" + bounds.height);

    Thread reader = new Thread(client::processMessages, "probe-reader");
    reader.setDaemon(true);
    reader.start();
    client.refreshFramebuffer();
    Thread.sleep(3000);
    BufferedImage image = client.getFrameBuffer(0, 0, bounds.width, bounds.height);
    ImageIO.write(image, "png", png);
    System.out.println("Frame written to " + png);
    client.close();
    System.exit(0);
  }
}
