#!/usr/bin/env python3
"""Drives the far end of dhz by hand: every part of its protocol, and what becomes of the command.

usage: dhz-host-test.py FILE, on a phone, with the program as the split's build made it or as Android
unpacked it (${TERMUX_APP__APK_PATH%/base.apk}/lib/arm64/libdhz-host-1.so). It runs as the app that calls
it, with Android's own shell and tools for commands, and not as the owner of a user: for that, dhz.
"""
import os
import signal
import subprocess
import sys
import threading
import time

if len(sys.argv) != 2:
    sys.exit(__doc__)
HOST = sys.argv[1]
ENV = {"PATH": "/system/bin", "ANDROID_ROOT": "/system", "ANDROID_DATA": "/data"}
INPUT, END, SIZE = 0, 1, 2
failed = []


def frame(kind, data=b""):
    return bytes([kind, len(data) >> 8, len(data) & 255]) + data


class Far:
    def __init__(self, *args):
        self.p = subprocess.Popen([HOST, *args], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE, env=ENV)
        self.out, self.err = bytearray(), bytearray()
        self.threads = [threading.Thread(target=self.read, args=(s, b), daemon=True)
                        for s, b in ((self.p.stdout, self.out), (self.p.stderr, self.err))]
        for t in self.threads:
            t.start()

    def read(self, stream, into):
        while True:
            data = os.read(stream.fileno(), 65536)
            if not data:
                return
            into.extend(data)

    def send(self, kind, data=b""):
        self.p.stdin.write(frame(kind, data))
        self.p.stdin.flush()

    def until(self, text, seconds=10):
        end = time.time() + seconds
        while time.time() < end:
            if text in bytes(self.out):
                return True
            time.sleep(0.02)
        return False

    def wait(self, seconds=15):
        try:
            status = self.p.wait(seconds)
        except subprocess.TimeoutExpired:
            self.p.kill()
            return "still there"
        for t in self.threads:
            t.join(3)
        return status


def check(name, ok, detail=""):
    print(("ok   " if ok else "FAIL ") + name + ("" if ok else "  " + detail))
    if not ok:
        failed.append(name)


def alive(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    return open(f"/proc/{pid}/stat").read().split(") ")[-1][0] != "Z"


# --- between pipes
f = Far("pipe", "/system/bin/sh", "-c", "echo out; echo err >&2; exit 7")
status = f.wait()
check("pipe: output, errors and status", (bytes(f.out), bytes(f.err), status) == (b"\0out\n", b"err\n", 7),
      repr((bytes(f.out), bytes(f.err), status)))

f = Far("pipe", "/system/bin/cat")
f.send(INPUT, b"hello\n")
f.send(INPUT, b"")
f.send(INPUT, b"again\n")
f.send(END)
status = f.wait()
check("pipe: input, then its end", (bytes(f.out), status) == (b"\0hello\nagain\n", 0), repr((bytes(f.out), status)))

# The input may be over for good after END, as it is for a test by hand: the command still finishes.
f = Far("pipe", "/system/bin/sh", "-c", "cat; sleep 1; echo late; exit 4")
f.send(INPUT, b"early\n")
f.send(END)
f.p.stdin.close()
status = f.wait()
check("pipe: input that closes after its end does not cut the command short", (bytes(f.out), status) == (b"\0early\nlate\n", 4),
      repr((bytes(f.out), status)))

f = Far("pipe", "/system/bin/sh", "-c", "cat; sleep 1; echo late")
f.p.stdin.write(frame(INPUT, b"whole\n") + bytes([INPUT, 0, 9]) + b"cut")
f.p.stdin.close()
status = f.wait()
time.sleep(1.5)
check("pipe: input that is cut off in a frame ends the command", status == 1 and b"late" not in f.out and f.out[0] == 0,
      repr((bytes(f.out), status)))

blob = os.urandom(3 * 1024 * 1024 + 17)
f = Far("pipe", "/system/bin/cat")
for at in range(0, len(blob), 65535):
    f.send(INPUT, blob[at:at + 65535])
f.send(END)
status = f.wait(60)
check("pipe: 3 MiB of any bytes come back as they were", (bytes(f.out[1:]) == blob, f.out[0], status) == (True, 0, 0),
      repr((len(f.out), status)))

f = Far("pipe", "/system/bin/sh", "-c", "kill -TERM $$")
check("pipe: 128 and the signal", f.wait() == 143)

f = Far("pipe", "/system/bin/sh", "-c", "kill -KILL $$")
check("pipe: 128 and SIGKILL", f.wait() == 137)

f = Far("pipe", "/nowhere/at-all", "x")
status = f.wait()
check("pipe: a command that is not there", (status, bytes(f.out)) == (127, b"\0") and b"No such file" in f.err,
      repr((status, bytes(f.out), bytes(f.err))))

f = Far("pipe", "/system/etc/hosts")
status = f.wait()
check("pipe: a command that may not run", status == 126 and b"ermission denied" in f.err, repr((status, bytes(f.err))))

f = Far("pipe", "/system/bin/sh", "-c", "echo $$ $(cut -d' ' -f6 /proc/$$/stat) $PPID; "
        "grep -E '^Sig(Blk|Ign)' /proc/self/status | tr -s '\\n\\t' ' '")
status = f.wait()
words = bytes(f.out[1:]).split()
check("pipe: the command leads a session of its own, under us",
      len(words) > 2 and words[0] == words[1] and int(words[2]) == f.p.pid, repr(bytes(f.out)))
ours = {l.split()[0]: l.split()[1] for l in open("/proc/self/status") if l.startswith(("SigBlk", "SigIgn"))}
theirs = dict(zip(words[3::2], words[4::2]))
print("     signals of the command:", {k.decode(): v.decode() for k, v in theirs.items()}, "of this test:", ours)
check("pipe: the command does not ignore SIGPIPE, as we do", int(theirs.get(b"SigIgn:", b"1000"), 16) & (1 << 12) == 0,
      repr((theirs, ours)))

# The command reads nothing: what we send does not hold us up for ever once it is gone.
f = Far("pipe", "/system/bin/sh", "-c", "sleep 1; exit 3")
try:
    for _ in range(64):
        f.send(INPUT, b"x" * 65535)
except BrokenPipeError:
    pass
try:
    f.p.stdin.close()
except BrokenPipeError:
    pass
check("pipe: a command that reads no more is no end of ours", f.wait() == 3)

# Gone with a word: what the command left running stays.
f = Far("pipe", "/system/bin/sh", "-c", "sleep 31 >/dev/null 2>&1 </dev/null & echo $!")
status = f.wait()
left = int(bytes(f.out[1:]).split()[0])
check("pipe: what the command left running stays when it is done", status == 0 and alive(left), repr((status, left)))
os.kill(left, signal.SIGKILL)

# Gone without a word: the whole session goes.
for how, name in ((signal.SIGKILL, "killed"), (signal.SIGTERM, "ended"), (None, "left without input")):
    f = Far("pipe", "/system/bin/sh", "-c", "sleep 32 >/dev/null 2>&1 </dev/null & echo $! $$; sleep 33")
    check(f"pipe ({name}): started", f.until(b"\n"), repr(bytes(f.out)))
    pids = [int(w) for w in bytes(f.out[1:]).split()]
    if how is None:
        f.p.stdin.close()
    else:
        os.kill(f.p.pid, how)
    status = f.wait()
    time.sleep(0.5)
    check(f"pipe ({name}): the command and what it started are gone with us",
          not any(alive(p) for p in pids), repr((status, pids, [alive(p) for p in pids])))
    print(f"     our status then: {status}")

# --- on a terminal
f = Far("terminal", "24 80", "xterm-test", "/system/bin/sh", "-c",
        "tty; stty size; echo $TERM; [ -t 0 ] && [ -t 1 ] && [ -t 2 ] && echo all three; "
        "echo $$ $(cut -d' ' -f6,7 /proc/$$/stat); exit 9")
status = f.wait()
lines = bytes(f.out[1:]).split(b"\r\n")
check("terminal: a terminal of that size and name on all three, and the status",
      status == 9 and f.out[0] == 0 and lines[0].startswith(b"/dev/pts/") and lines[1:4] == [b"24 80", b"xterm-test", b"all three"],
      repr((status, bytes(f.out))))
last = lines[4].split() if len(lines) > 4 else []
check("terminal: the command leads a session, and the terminal is its controlling one",
      len(last) == 3 and last[0] == last[1] and last[2] != b"0", repr(lines))

f = Far("terminal", "30 90", "dumb", "/system/bin/sh", "-i")
check("terminal: a shell with job control", f.until(b"$ ") and b"job control" not in f.out and b"tty" not in f.out, repr(bytes(f.out)))
f.send(SIZE, b"41 101")
f.send(INPUT, b"stty size\n")
check("terminal: a new size", f.until(b"41 101"), repr(bytes(f.out)))
f.send(SIZE, b"")
f.send(SIZE, b"nonsense here")
f.send(INPUT, b"stty size; echo kept\n")
check("terminal: a size that is none changes nothing", f.until(b"41 101\r\nkept"), repr(bytes(f.out[-200:])))
f.send(INPUT, b"sleep 34\n")
time.sleep(0.5)
began = time.time()
f.send(INPUT, b"\x03")
check("terminal: an interrupt reaches the command in front", f.until(b"^C\r\n130|") and time.time() - began < 5, repr(bytes(f.out[-200:])))
f.send(INPUT, b"sleep 35 &\n")
f.send(INPUT, b"jobs; exit 5\n")
status = f.wait()
check("terminal: the shell's own status, with a job left behind", status == 5 and b"sleep 35" in f.out, repr((status, bytes(f.out[-300:]))))

f = Far("terminal", "24 80", "dumb", "/system/bin/sh", "-c", "sleep 36 & echo last words")
began = time.time()
status = f.wait()
took = time.time() - began
check("terminal: the last output arrives, and a job that keeps the terminal does not hold us",
      status == 0 and b"last words\r\n" in f.out and took < 3, repr((status, bytes(f.out), took)))
subprocess.run(["/system/bin/pkill", "-f", "sleep 3[56]"], env=ENV)

f = Far("terminal", "24 80", "dumb", "/system/bin/sh", "-c", "seq 1 20000")
status = f.wait(60)
want = b"".join(b"%d\r\n" % n for n in range(1, 20001))
check("terminal: much output arrives whole", status == 0 and bytes(f.out[1:]) == want, repr((status, len(f.out), len(want))))

for how, name in ((END, "the end of dhz's terminal"), (None, "killed")):
    f = Far("terminal", "24 80", "dumb", "/system/bin/sh", "-c", "sleep 37 & echo $! $$; sleep 38")
    check(f"terminal ({name}): started", f.until(b"\n"), repr(bytes(f.out)))
    pids = [int(w) for w in bytes(f.out[1:]).split()]
    if how is None:
        os.kill(f.p.pid, signal.SIGKILL)
    else:
        f.send(END)
    status = f.wait()
    time.sleep(0.5)
    check(f"terminal ({name}): the command and what it started are gone with us",
          not any(alive(p) for p in pids), repr((status, pids)))
    print(f"     our status then: {status}")

f = Far("nonsense")
status = f.wait()
check("called by hand: says what it is", status == 1 and b"far end of dhz" in f.err and not f.out, repr((status, bytes(f.err))))

time.sleep(0.5)
strays = subprocess.run(["/system/bin/sh", "-c", "pgrep -x " + os.path.basename(HOST)[:15] + "; pgrep -f '^sleep 3[0-9]'"],
                        env=ENV, capture_output=True).stdout.split()
check("nothing of it is left", not strays, repr(strays))
print("\n%d failed" % len(failed) if failed else "\nall passed")
sys.exit(1 if failed else 0)
