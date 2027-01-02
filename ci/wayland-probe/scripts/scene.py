"""Native Wayland witness, independent of OculiX and AWT."""
import os
from pathlib import Path
import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Gdk", "4.0")
from gi.repository import Gdk, Gio, Gtk

folder = Path(os.environ["PROBE_DIR"])
desktop = os.environ["XDG_CURRENT_DESKTOP"].upper()
number = os.environ["PROBE_PASS"]
accent = "#0eae98" if number == "1" else "#e86b34"


def activate(app):
    display = Gdk.Display.get_default()
    if "Wayland" not in display.__gtype__.name:
        raise RuntimeError("GTK is not on Wayland")
    css = Gtk.CssProvider()
    css.load_from_data(("""
        window {background: #10233c; color: white;}
        .band {background: %s; color: white; font: bold 34px Sans; padding: 28px;}
        .title {font: bold 26px Sans; padding: 20px;}
        .body {font: 18px Sans; padding: 14px;}
    """ % accent).encode())
    Gtk.StyleContext.add_provider_for_display(display, css, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
    win = Gtk.ApplicationWindow(application=app, title="OculiX Wayland")
    box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
    for style, label in [
        ("title", "OculiX V5   /   " + desktop),
        ("band", "WAYLAND    0" + number),
        ("body", "Écran · façade · 12,50 €"),
    ]:
        item = Gtk.Label(label=label)
        item.add_css_class(style)
        box.append(item)
    win.set_child(box)
    win.set_default_size(480, 260)
    win.connect("map", lambda *_: (folder / "mapped").write_text(display.get_name()))
    win.present()


app = Gtk.Application(application_id="org.oculix.WaylandProbe",
                      flags=Gio.ApplicationFlags.NON_UNIQUE)
app.connect("activate", activate)
raise SystemExit(app.run([]))
