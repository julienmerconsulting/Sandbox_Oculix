# Jython, executed only through the public -r path.
from java.io import File
from java.lang import System, Thread
from org.oculix.wayland.robot import WaylandRobotException
from javax.imageio import ImageIO
from org.sikuli.script import Screen
from org.sikuli.support.devices import WaylandBackend

folder = System.getenv("PROBE_DIR")
if not File(folder, "started").createNewFile():
    File(folder, "duplicate").createNewFile()
    raise AssertionError("Script started twice")
desktop = System.getenv("XDG_CURRENT_DESKTOP")
if not WaylandBackend.active():
    raise AssertionError("Wayland backend inactive")
screen = Screen(0)
bounds = screen.getBounds()
print("Desktop %s display %s screen %s" % (desktop, System.getenv("WAYLAND_DISPLAY"), bounds))
if Screen.getNumberScreens() != 1 or bounds.width < 480 or bounds.height < 260:
    raise AssertionError("Invalid virtual desktop geometry")
target = (14, 174, 152) if System.getenv("PROBE_PASS") == "1" else (232, 107, 52)
for attempt in range(5):
    try:
        image = screen.capture().getImage()
    except WaylandRobotException as error:
        print("Capture attempt %d failed: %s" % (attempt + 1, error))
        if attempt == 4:
            raise
        Thread.sleep(700)
        continue
    if not ImageIO.write(image, "png", File(folder, "desktop.png")):
        raise AssertionError("PNG unavailable")
    if image.getWidth() != bounds.width or image.getHeight() != bounds.height:
        raise AssertionError("Capture and screen geometry disagree")
    hits = 0
    for y in range(0, bounds.height, 5):
        for x in range(0, bounds.width, 5):
            rgb = image.getRGB(x, y)
            if (abs(((rgb >> 16) & 255) - target[0]) <= 16 and
                abs(((rgb >> 8) & 255) - target[1]) <= 16 and
                abs((rgb & 255) - target[2]) <= 16):
                hits += 1
    print("Matching samples: %d" % hits)
    if 250 <= hits < bounds.width * bounds.height / 50:
        break
    Thread.sleep(700)
else:
    raise AssertionError("GTK witness missing, stale or obscured")
File(folder, "passed").createNewFile()
raise SystemExit(37)
