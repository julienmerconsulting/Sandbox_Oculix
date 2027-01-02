"""An ordinary native application on the logged-in desktop."""
from pathlib import Path
import os
import sys
import gi

gi.require_version("Gdk", "4.0")
gi.require_version("Gtk", "4.0")
from gi.repository import Gdk, GLib, Gtk

step = int(sys.argv[1])
folder = Path(os.environ.get("OCULIX_PROBE_OUTPUT", Path.home() / "evidence")) / str(step)
palette = {1: "#116fc4", 2: "#bd3954"}


def painted():
    (folder / "painted").write_text("mapped")
    return GLib.SOURCE_REMOVE


def open_window(app):
    display = Gdk.Display.get_default()
    (folder / "gtk.txt").write_text(display.__gtype__.name + " " + display.get_name())
    if "Wayland" not in display.__gtype__.name:
        raise RuntimeError("Not a native Wayland client")
    css = Gtk.CssProvider()
    css.load_from_data(("""
        window {background-color: #152034; color: white;}
        label {padding: 20px; font: 20px Sans;}
        .stage {background-color: %s; font: bold 32px Sans; padding: 38px;}
        .text {color: #c1e3ff; font: 18px Sans;}
    """ % palette[step]).encode())
    Gtk.StyleContext.add_provider_for_display(display, css, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
    win = Gtk.ApplicationWindow(application=app, title="OculiX V5")
    win.set_default_size(488, 280)
    column = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
    for title, style in [("OculiX   /   Wayland", "header"),
                         ("Capture %02d" % step, "stage"),
                         ("Écran · café · 19,90 €", "text")]:
        label = Gtk.Label(label=title)
        label.add_css_class(style)
        column.append(label)
    win.set_child(column)
    win.connect("map", lambda *_: GLib.timeout_add(1300, painted))
    win.present()


app = Gtk.Application(application_id="org.oculix.DesktopWitness")
app.connect("activate", open_window)
sys.exit(app.run([]))
