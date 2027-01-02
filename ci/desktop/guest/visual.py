# Public Jython script. Only pixels captured by OculiX can pass.
from java.io import File
from java.lang import System
from javax.imageio import ImageIO
from org.sikuli.script import Screen
from org.sikuli.support.devices import WaylandBackend

number = System.getenv("PROBE_PASS")
root = System.getenv("OCULIX_PROBE_OUTPUT")
folder = File(root, number) if root else File(System.getProperty("user.home"), "evidence/" + number)
if not File(folder, "started").createNewFile():
    File(folder, "duplicate").createNewFile()
    raise AssertionError("Unexpected second execution")
if not WaylandBackend.active():
    raise AssertionError("No native Wayland backend")
screen = Screen(0)
bounds = screen.getBounds()
print("Screen %s on %s" % (bounds, System.getenv("WAYLAND_DISPLAY")))
if Screen.getNumberScreens() != 1 or bounds.width < 540 or bounds.height < 350:
    raise AssertionError("Unexpected desktop geometry")
png = File(folder, "desktop.png")
if not ImageIO.write(screen.capture().getImage(), "png", png):
    raise AssertionError("PNG encoding failed")
img = ImageIO.read(png)
if img is None or img.getWidth() != bounds.width or img.getHeight() != bounds.height:
    raise AssertionError("Invalid PNG size")
target = {"1": (17, 111, 196), "2": (189, 57, 84)}[number]
hits = 0
for y in range(0, bounds.height, 6):
    for x in range(0, bounds.width, 6):
        rgb = img.getRGB(x, y)
        if (abs(((rgb >> 16) & 255) - target[0]) <= 12 and
            abs(((rgb >> 8) & 255) - target[1]) <= 12 and
            abs((rgb & 255) - target[2]) <= 12):
            hits += 1
print("Witness samples %d" % hits)
if not 400 <= hits <= (bounds.width * bounds.height // 72):
    raise AssertionError("Missing or incorrect witness")
File(folder, "passed").createNewFile()
raise SystemExit(37)
