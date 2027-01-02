"""Capture the VM's physical scanout through QMP. Never supply these pixels to the test."""
import json
import pathlib
import socket
import sys

sock = socket.socket(socket.AF_UNIX)
sock.settimeout(15)
sock.connect(sys.argv[1])
stream = sock.makefile("r")
assert "QMP" in json.loads(stream.readline())


def request(command, **args):
    sock.sendall((json.dumps({"execute": command, "arguments": args}) + "\n").encode())
    for line in stream:
        reply = json.loads(line)
        if "error" in reply:
            raise RuntimeError(reply["error"])
        if "return" in reply:
            return
    raise RuntimeError("QMP disconnected")


request("qmp_capabilities")
if sys.argv[2] == "skip-tour":
    request("send-key", keys=[{"type": "qcode", "data": "esc"}])
elif sys.argv[2] == "quit":
    request("quit")
else:
    request("screendump", filename=str(pathlib.Path(sys.argv[2]).resolve()), format="png")
