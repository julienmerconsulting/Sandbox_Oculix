# Focus probe, OculiX side.
#
# Question: A and B are two windows of the same process, A has the keyboard.
# Does App.focus("unique title of B") really give the keyboard to B?
#
# The script asks the witness to put A in front, waits for its confirmation,
# calls App.focus(title of B) and types. No click, and nothing that could
# activate B between the call and the typing. The verdict is not given here:
# the witness reads its own two fields.
#
# Before anything else it checks, from this very process and without activating
# any window, that OculiX sees both titles on the PID of the witness. If it does
# not, App.focus could not find B by its title: the probe stops there, types
# nothing, and says so.
#
# Environment: FOCUS_PROBE_DIR, FOCUS_TITLE_A, FOCUS_TITLE_B, FOCUS_TEXT,
# FOCUS_SETTLE_SECONDS.

import time

from java.awt import SplashScreen, Window
from java.io import File
from java.lang import System
from org.sikuli.script import App, Screen

work = System.getenv("FOCUS_PROBE_DIR")
titleA = System.getenv("FOCUS_TITLE_A")
titleB = System.getenv("FOCUS_TITLE_B")
text = System.getenv("FOCUS_TEXT")
settle = float(System.getenv("FOCUS_SETTLE_SECONDS") or "1")


def content(name):
    lines = []
    f = open(File(work, name).getPath())
    try:
        for line in f:
            lines.append(line.rstrip())
    finally:
        f.close()
    return " | ".join(lines)


def diagnose(label, app):
    # Diagnosis only: these are the very behaviours under test, they decide nothing.
    try:
        print("PROBE: %s: App.focusedWindow() = %s" % (label, App.focusedWindow()))
    except Exception as e:
        print("PROBE: %s: App.focusedWindow() raised %s" % (label, e))
    if app is not None:
        try:
            print("PROBE: %s: app = %s, isRunning = %s, hasFocus = %s"
                  % (label, app, app.isRunning(0), app.hasFocus()))
        except Exception as e:
            print("PROBE: %s: app state raised %s" % (label, e))


# The IDE jar shows a splash and may open windows of its own: none of them may
# stay in front of the witness.
splash = SplashScreen.getSplashScreen()
if splash is not None:
    splash.close()
    print("PROBE: native splash closed")
for win in Window.getWindows():
    if win.isShowing():
        print("PROBE: closing window " + win.getClass().getName())
        win.dispose()

print("PROBE: exchange directory = %s" % work)
print("PROBE: title of B = %s" % titleB)
print("PROBE: text to type = %s" % text)
print("PROBE: pause between App.focus and the typing = %s s" % settle)
print("PROBE: witness = %s" % content("witness-ready.txt"))

def save(name, line):
    f = open(File(work, name).getPath(), "w")
    try:
        f.write(line + "\n")
    finally:
        f.close()


def witness_pid():
    f = open(File(work, "witness-ready.txt").getPath())
    try:
        for line in f:
            if line.startswith("PID: "):
                return int(line[5:].strip())
    finally:
        f.close()
    return -1


def titles_of(pid):
    # Listing only: App.getApps() and App.getWindows() read, they activate nothing.
    titles = []
    for candidate in App.getApps():
        if candidate.getPID() == pid:
            for window in candidate.getWindows():
                titles.append(u"%s" % window.getName())
    return titles


# What OculiX sees of the witness, before any focus call.
precheck = None
pid = witness_pid()
try:
    seen = titles_of(pid)
    print("PROBE: windows OculiX lists for PID %d: %s" % (pid, seen))
    save("precheck.txt", "PID %d, titles listed by OculiX: %s" % (pid, " ; ".join(seen)))
    if titleB not in seen:
        precheck = ("REASON: BRAVO NOT VISIBLE: OculiX lists no window titled exactly '%s' for the "
                    "witness PID %d (titles listed: %s). Nothing was typed." % (titleB, pid, seen))
    elif titleA not in seen:
        precheck = ("REASON: ALPHA NOT VISIBLE: OculiX lists no window titled exactly '%s' for the "
                    "witness PID %d (titles listed: %s). Nothing was typed." % (titleA, pid, seen))
except Exception as e:
    precheck = ("REASON: VISIBILITY CHECK NOT AVAILABLE with this jar: %s. Nothing was typed." % e)

armed = False
if precheck is not None:
    print("PROBE: " + precheck)
    save("precheck-failed.txt", precheck)
else:
    print("PROBE: both titles are visible on PID %d" % pid)
    # The initial state is the witness's to establish and to confirm.
    File(work, "arm-request").createNewFile()
    deadline = time.time() + 30
    while time.time() < deadline:
        if File(work, "armed.txt").exists():
            armed = True
            break
        if File(work, "arm-failed.txt").exists():
            break
        time.sleep(0.1)

if precheck is not None:
    pass
elif not armed:
    reason = "no answer from the witness within 30 s"
    if File(work, "arm-failed.txt").exists():
        reason = content("arm-failed.txt")
    print("PROBE: INITIAL STATE NOT ESTABLISHED: %s" % reason)
    print("PROBE: nothing was typed")
else:
    print("PROBE: witness confirms: %s" % content("armed.txt"))

    # The two lines under test. Nothing between them but an optional pause.
    app = App.focus(titleB)
    if settle > 0:
        time.sleep(settle)
    typed = Screen().type(text)

    print("PROBE: App.focus returned %s" % app)
    print("PROBE: type() returned %s" % typed)
    diagnose("after the typing", app)
    print("PROBE: SCRIPT DONE")
