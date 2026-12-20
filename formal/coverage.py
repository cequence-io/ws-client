#!/usr/bin/env python3
"""How much of the shipped code each verification layer covers - the block in the README.

A unit is a file, or one member (a class, an object, a def) found by a regular expression in
its file; a member runs through its closing bracket. A line counts when it holds code: blank
lines and comments do not. The shipped code is every tracked, hand-written `src/main` Scala /
Java file of a published module (the Pekko mirrors are generated from the Akka modules and
the testkit and verification modules are never published).

  coverage.py            check: the README block is current (exit 2 if not)
  coverage.py --write    regenerate the block in README.md
  coverage.py --print    print it

Standard library only; needs git. Counts what a layer is ABOUT, not what its tests execute:
a TLA+ spec or a model check of a class says something about its synchronization, a
small-scope spec compares an implementation with a model on a small scope - neither is line
coverage, and only the Lean column is a proof about the code's own lines.
"""
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
README = ROOT / "README.md"
START = "<!-- verification-stats:start -->"
END = "<!-- verification-stats:end -->"

CORE = "ws-client-core/src/main/scala/io/cequence/wsclient/"
AKKA = "ws-client-core-akka/src/main/scala/io/cequence/wsclient/"
FS2 = "ws-client-fs2/src/main/scala/io/cequence/wsclient/"
JDK = "ws-client-jdk/src/main/scala/io/cequence/wsclient/"
ZIO = "ws-client-zio/src/main/scala/io/cequence/wsclient/"

WIRE = CORE + "service/ws/WireFormat.scala"
MULTIPART = CORE + "service/ws/MultipartFormData.scala"
FRAMES = CORE + "service/JsonStreamFrames.scala"
BYTE_FRAMING = CORE + "stream/ByteFraming.scala"
TRANSFORMERS = CORE + "stream/StreamTransformers.scala"
NEUTRAL_RUNNER = CORE + "stream/impl/NeutralRunner.scala"
ZIO_INTEROP = ZIO + "stream/ZioInterop.scala"

# a unit: (path, regex of the member's first line | None for the whole file | a directory)
# a row: label, units, units left out, what each layer says about it. A cell is "proved" (the
# code's own lines, for every input), "model" (a model of the code is proved and the code is
# compared with it), "conformance" (a hand-written Lean driver is run against the shipped
# code), or a tick.
ROWS = [
    (
        "Query encoding: `WireFormat.encodeQueryComponent`, `url`",
        [(WIRE, r"def encodeQueryComponent\("), (WIRE, r"def url\(")],
        [],
        {"lean": "proved"},
    ),
    (
        "Multipart parameter encoding: `MultipartParams`",
        [
            (MULTIPART, r"def escape\("),
            (MULTIPART, r"def quoted\("),
            (MULTIPART, r"def dataPartName\("),
            (MULTIPART, r"def isTokenChar\("),
        ],
        [],
        {"lean": "proved"},
    ),
    (
        "SSE frames: `JsonStreamFrames.parseFrame`",
        [
            (FRAMES, r"val EndOfStreamToken"),
            (FRAMES, r"sealed trait FrameResult"),
            (FRAMES, r"case object EndOfStream extends"),
            (FRAMES, r"final case class JsonFrame\("),
            (FRAMES, r"case object Skip extends"),
            (FRAMES, r"def isComment\("),
            (FRAMES, r"val LineBreak"),
            (FRAMES, r"def parseFrame\("),
        ],
        # the JSON parse's error mapping: outside the model (the extractor drops the handlers)
        [(FRAMES, r"\} catch \{")],
        {"lean": "proved"},
    ),
    (
        "Both delimiter framers: the two `DelimiterFramer` classes",
        [
            (BYTE_FRAMING, r"final class DelimiterFramer\("),
            (TRANSFORMERS, r"final class DelimiterFramer\("),
        ],
        [],
        {"lean": "proved", "small": "✔"},
    ),
    (
        "`ByteFraming.delimiter`, the stage that runs a framer",
        [(BYTE_FRAMING, r"def delimiter\(")],
        [],
        {"lean": "conformance", "small": "✔"},
    ),
    (
        "`TransformPublisher`, the jdk / zio-http stream stage",
        [(CORE + "stream/TransformPublisher.scala", None)],
        [],
        {"tla": "✔", "lincheck": "✔"},
    ),
    (
        "Bridges: `CursorPublisher`, `SubscriberCursor`, `AsyncBroadcastHub`, `ZioCursor`",
        [
            (CORE + "stream/impl/CursorPublisher.scala", None),
            (CORE + "stream/impl/SubscriberCursor.scala", None),
            (CORE + "stream/AsyncBroadcastHub.scala", None),
            (ZIO_INTEROP, r"final class ZioCursor\["),
            (ZIO_INTEROP, r"object ZioCursor"),
        ],
        [],
        {"tla": "✔", "lincheck": "✔"},
    ),
    (
        "The neutral preflight, `NeutralRunner.startPreflight`",
        [(NEUTRAL_RUNNER, r"def startPreflight\[")],
        [],
        {"tla": "✔", "lincheck": "✔"},
    ),
    (
        "`AsyncCall` run loop: `CallRunner`",
        [(CORE + "stream/impl/CallRunner.scala", None)],
        [],
        {"lean": "model", "tla": "✔", "lincheck": "✔", "small": "✔"},
    ),
    (
        "ZIO timeout helper lifetime: `ZioCallCompiler.awaitWithin`",
        [(ZIO + "stream/ZioCallCompiler.scala", r"def awaitWithin\[")],
        [],
        {"tla": "✔", "small": "✔"},
    ),
    (
        "ZIO preflight hand-over: `ZioHandOver`",
        [(ZIO + "stream/ZioHandOver.scala", None)],
        [],
        {"tla": "✔"},
    ),
    (
        "JDK stream cancellation: `CancellableFuturePublisher`, `CancellablePublisherHandler`",
        [(JDK + "service/ws/CancellableFuturePublisher.scala", None)],
        [],
        {"tla": "✔"},
    ),
    (
        "`AsyncCall` on ZIO, remaining compiler code: `ZioCallCompiler`",
        [(ZIO + "stream/ZioCallCompiler.scala", None)],
        [(ZIO + "stream/ZioCallCompiler.scala", r"def awaitWithin\[")],
        {"small": "✔"},
    ),
    (
        "Stream operators: the neutral, Akka / Pekko, fs2 and ZIO interpreters",
        [
            (CORE + "stream/impl/NeutralCompiler.scala", None),
            (NEUTRAL_RUNNER, None),
            (AKKA + "stream/SourceCompiler.scala", None),
            (AKKA + "stream/stages/", None),
            (FS2 + "stream/Fs2Compiler.scala", None),
            (ZIO + "stream/ZioCompiler.scala", None),
        ],
        # what no operator spec reaches: `concurrently`'s stage, the Akka native preflight
        [
            (NEUTRAL_RUNNER, r"def startPreflight\["),
            (AKKA + "stream/stages/ConcurrentTaskStage.scala", None),
            (AKKA + "stream/SourceCompiler.scala", r"  def preflight\[A\]\("),
            (AKKA + "stream/SourceCompiler.scala", r"  def startPreflight\[A\]\("),
        ],
        {"small": "✔"},
    ),
]

LAYERS = [
    ("lean", "Lean"),
    ("tla", "TLA+"),
    ("lincheck", "Lincheck"),
    ("small", "Small-scope"),
]

CHAR = re.compile(r"'(?:\\u[0-9a-fA-F]{4}|\\.|[^\\'])'")


def scan(text):
    """Per line: (the line without comments and with string literals emptied, holds code)."""
    out = []
    block = 0
    triple = False
    for raw in text.split("\n"):
        skeleton = []
        code = False
        i = 0
        n = len(raw)
        while i < n:
            if block:
                if raw.startswith("/*", i):
                    block += 1
                    i += 2
                elif raw.startswith("*/", i):
                    block -= 1
                    i += 2
                else:
                    i += 1
            elif triple:
                code = True
                j = raw.find('"""', i)
                if j < 0:
                    i = n
                else:
                    triple = False
                    i = j + 3
            elif raw.startswith("//", i):
                break
            elif raw.startswith("/*", i):
                block = 1
                i += 2
            elif raw.startswith('"""', i):
                triple = True
                code = True
                i += 3
            elif raw[i] == '"':
                code = True
                i += 1
                while i < n and raw[i] != '"':
                    i += 2 if raw[i] == "\\" else 1
                i += 1
            elif raw[i] == "'" and CHAR.match(raw, i):
                code = True
                i = CHAR.match(raw, i).end()
            else:
                if not raw[i].isspace():
                    code = True
                skeleton.append(raw[i])
                i += 1
        out.append(("".join(skeleton), code))
    return out


def indent(line):
    return len(line) - len(line.lstrip())


def member(lines, scanned, pattern, where):
    """The line numbers of the member whose first line matches the pattern."""
    starts = [i for i, line in enumerate(lines) if re.search(pattern, line) and scanned[i][1]]
    if len(starts) != 1:
        sys.exit(f"{where}: `{pattern}` matches {len(starts)} lines - update coverage.py")
    start = starts[0]
    base = indent(lines[start])
    depth = 0
    i = start
    while i < len(lines):
        skeleton = scanned[i][0]
        depth += sum(skeleton.count(c) for c in "({[") - sum(skeleton.count(c) for c in ")}]")
        if depth <= 0:
            j = i + 1
            while j < len(lines) and not scanned[j][1]:
                j += 1
            if j >= len(lines) or indent(lines[j]) <= base:
                break
        i += 1
    return {k for k in range(start, min(i, len(lines) - 1) + 1) if scanned[k][1]}


def tracked():
    out = subprocess.check_output(["git", "ls-files"], cwd=ROOT, text=True)
    return [f for f in out.splitlines() if (ROOT / f).exists()]


def shipped(files):
    """Every hand-written main source file of a published module."""
    keep = re.compile(r"^((?:ws-client-|json-repair)[a-z0-9-]*)/src/main/.*\.(scala|java)$")
    skip = {"ws-client-testkit", "ws-client-verification"}
    found = [f for f in files if (m := keep.match(f)) and m.group(1) not in skip]
    # a Scala 3 twin of a Scala 2 file is the same code for another compiler: counted once
    present = set(found)
    return [
        f
        for f in found
        if "/src/main/scala-3/" not in f
        or f.replace("/src/main/scala-3/", "/src/main/scala-2/") not in present
    ]


def lines_of(unit, files, cache):
    path, pattern = unit
    found = [f for f in files if f == path or (path.endswith("/") and f.startswith(path))]
    if not found:
        sys.exit(f"{path}: no such file - update coverage.py")
    result = set()
    for f in found:
        if f not in cache:
            text = (ROOT / f).read_text()
            cache[f] = (text.split("\n"), scan(text))
        lines, scanned = cache[f]
        if pattern is None:
            result |= {(f, i) for i in range(len(lines)) if scanned[i][1]}
        else:
            result |= {(f, i) for i in member(lines, scanned, pattern, f)}
    return result


def lean_size():
    base = ROOT / "formal/lean"
    sources = sorted((base / "WsClientProofs").rglob("*.lean"))
    generated = hand = declarations = 0
    for f in sources:
        text = f.read_text()
        n = len(text.splitlines())
        if "GENERATED" in "\n".join(text.splitlines()[:8]):
            generated += n
        else:
            hand += n
        declarations += len(
            re.findall(r"^\s*(?:private |protected )?(?:theorem|lemma)\s", text, re.M)
        )
    headline = (base / "Axioms.lean").read_text().count("#print axioms")
    return hand, generated, declarations, headline


def tla_size():
    base = ROOT / "formal/tla"
    specs = sorted(base.glob("*.tla"))
    return (
        len(specs),
        sum(len(f.read_text().splitlines()) for f in specs),
        len(list(base.glob("*.cfg"))),
        len(list((base / "mutants").glob("*.patch"))),
    )


def block():
    files = tracked()
    code = shipped(files)
    cache = {}
    total = set()
    for f in code:
        text = (ROOT / f).read_text()
        cache[f] = (text.split("\n"), scan(text))
        total |= {(f, i) for i, (_, c) in enumerate(cache[f][1]) if c}
    rows = []
    seen = set()
    for label, units, left_out, cells in ROWS:
        selected = set().union(*(lines_of(u, files, cache) for u in units))
        for u in left_out:
            selected -= lines_of(u, files, cache)
        if selected & seen:
            sys.exit(f"`{label}` overlaps an earlier row - update coverage.py")
        if not selected <= total:
            sys.exit(f"`{label}` lies outside the shipped code - update coverage.py")
        seen |= selected
        rows.append((label, selected, cells))

    def pct(n):
        return f"{100 * n / len(total):.1f}%"

    out = [START, "<!-- generated by formal/coverage.py --write - do not edit -->", ""]
    out.append("| Shipped code | Lines | " + " | ".join(name for _, name in LAYERS) + " |")
    out.append("|---|---:|" + ":---:|" * len(LAYERS))
    for label, selected, cells in rows:
        marks = " | ".join(cells.get(key, "") for key, _ in LAYERS)
        out.append(f"| {label} | {len(selected):,} | {marks} |")
    rest = len(total) - len(seen)
    out.append(
        f"| Everything else: the engines, adapters, `json-repair`, the rest of the stream "
        f"layer (tests only) | {rest:,} | | | | |"
    )
    out.append(f"| **Shipped code** | **{len(total):,}** | | | | |")

    def covered(key, accepted):
        return sum(len(s) for _, s, cells in rows if cells.get(key) in accepted)

    proved = covered("lean", {"proved"})
    model = covered("lean", {"model"})
    anything = len(seen)
    counts = {key: covered(key, {"✔"}) for key, _ in LAYERS}
    counts["lean"] = proved
    out.append(
        "| **Lines the layer covers** | | "
        + " | ".join(f"{counts[key]:,} ({pct(counts[key])})" for key, _ in LAYERS)
        + " |"
    )
    out.append("")
    out.append(
        f"Of the {len(total):,} lines of shipped code (the handwritten `src/main` Scala and Java "
        f"of every published module, comments and blank lines left out), **{proved:,} "
        f"({pct(proved)}) are proved for every input**, {model:,} more are the run loop of "
        f"`AsyncCall`, whose model is proved and which is compared with it, and "
        f"**{anything:,} ({pct(anything)}) are in a unit that at least one layer checks**. "
        f"The Lean column counts only the lines the extractor translated: a proof is about "
        f"exactly those (the framers' for inputs of at most `Int.MaxValue - 8` bytes)."
    )
    out.append("")
    hand, generated, declarations, headline = lean_size()
    specs, tla_lines, configs, mutants = tla_size()
    out.append(
        f"Size of the checks: Lean {hand + generated:,} lines ({generated:,} of them "
        f"generated by the extractors), {declarations} theorems and lemmas, {headline} headline "
        f"theorems; TLA+ {specs} specs in {tla_lines:,} lines, {configs} configurations, "
        f"{mutants} mutants (each a seeded bug a check must reject)."
    )
    out.append(END)
    return "\n".join(out) + "\n"


def main(argv):
    text = block()
    if "--print" in argv:
        sys.stdout.write(text)
        return 0
    readme = README.read_text()
    if START not in readme or END not in readme:
        sys.exit(f"README.md has no {START} / {END} markers")
    head, rest = readme.split(START, 1)
    _, tail = rest.split(END, 1)
    updated = head + text.rstrip("\n") + tail
    if "--write" in argv:
        README.write_text(updated)
        return 0
    if updated != readme:
        print("README.md: the verification numbers are stale - run formal/coverage.py --write")
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
