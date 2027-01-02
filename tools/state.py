"""List writes and reads of headset Kotlin fields after :app:compileHeadsetDebugKotlin.

Use the JDK disassembler to distinguish properties with the same name. Include
Compose delegates. Skip field initialization and mutations inside referenced objects.
Optional arguments select owners, for example Hub Safety World Answer Link.
Use --summary to count fields, writer methods per field, fields with a writer
in another JVM class, and lines in each source file that declares those fields.
A nested class counts as another class.
"""

import argparse
from collections import defaultdict
import os
from pathlib import Path
import re
import subprocess
import sys


PACKAGE = "io.github.haor.overlap."
SPATIAL = Path(__file__).resolve().parents[1] / "apps/spatial"
CLASSES = (
    Path("app/build/tmp/kotlin-classes/headsetDebug"),
    Path("pico/build/tmp/kotlin-classes/headsetDebug"),
    Path("logic/build/classes/kotlin/main"),
)


def inventory(owners=()):
    files = []
    for root in CLASSES:
        folder = SPATIAL / root / PACKAGE.rstrip(".").replace(".", "/")
        classes = sorted(p.relative_to(SPATIAL) for p in folder.glob("*.class"))
        if not classes:
            sys.exit("Run :app:compileHeadsetDebugKotlin in apps/spatial first.")
        files.extend(classes)
    javap = Path(os.environ["JAVA_HOME"], "bin", "javap") if "JAVA_HOME" in os.environ else "javap"
    lines = subprocess.check_output(
        [
            javap, "-J-Duser.language=en", "-J-Xmx384m", "-J-XX:ActiveProcessorCount=3",
            "-p", "-c", *files,
        ],
        cwd=SPATIAL,
        text=True,
    )
    fields = {}
    callers = defaultdict(set)
    sites = defaultdict(list)
    for line in lines.splitlines():
        if line.startswith("Compiled from "):
            source = line.split('"')[1]
        elif line.endswith(" {") and not line.startswith(" "):
            owner = line.split(PACKAGE, 1)[1].split()[0].split("<")[0]
        elif line.startswith("  ") and not line.startswith("   "):
            if "(" in line or line == "  static {};":
                method = line.split("(")[0].split()[-1]
                if method.startswith(PACKAGE) or method == "{};":
                    method = "init"
                continue
            name = line.split()[-1].rstrip(";")
            if not name.removesuffix("$delegate").isidentifier():
                continue
            # Skip the state of the coroutine itself.
            if "$" in owner and name in {"label", "result"}:
                continue
            if " final " not in line or ("MutableState" in line and name.endswith("$delegate")):
                fields[owner, name] = source
        elif "// " in line:
            op = re.search(r"\d+: (\w+) .*// (Field|Method|InterfaceMethod) ([^:]+):", line)
            if not op:
                continue
            instruction, kind, target = op.groups()
            path, _, name = target.rpartition(".")
            if path and not path.replace("/", ".").startswith(PACKAGE):
                continue
            key = (path.split("/")[-1] if path else owner, name)
            if kind == "Field":
                if method == "init" and owner == key[0] and instruction.startswith("put"):
                    continue
                sites[key].append((instruction.startswith("put"), (owner, method)))
            else:
                callers[key].add((owner, method))

    def users(site, write, delegate, visited):
        cls, method = site
        # The setter of a delegate only reads the field that holds it.
        write = write or delegate and method.startswith("set")
        if (site, write) in visited:
            return
        visited.add((site, write))
        # Follow accessors through nested classes and read-only properties.
        if callers[site] and re.match(r"access\$|(?:get|set|is)[A-Z]", method):
            for caller in callers[site]:
                yield from users(caller, write, delegate, visited)
        else:
            yield write, f"{cls}.{method}"

    for (cls, name), source in sorted(fields.items()):
        if owners and cls.split("$")[0] not in owners:
            continue
        reads, writes = set(), set()
        for write, site in sites[cls, name]:
            for changes, user in users(site, write, name.endswith("$delegate"), set()):
                (writes if changes else reads).add(user)
        yield source, cls, name.removesuffix("$delegate"), writes, reads


def summary(rows):
    counts = defaultdict(lambda: [0, 0, 0])
    for source, cls, _, writes, _ in rows:
        outside = any(site.partition(".")[0] != cls for site in writes)
        counts[source][0] += 1
        counts[source][1] += len(writes)
        counts[source][2] += outside
    files = {
        path.name: path
        for source in ("app/src/main", "app/src/headset", "pico/src/main", "logic/src/main")
        for path in (SPATIAL / source / "kotlin").glob("*.kt")
    }
    print("Source                 Fields  Writers  Outside  Lines")
    total = [0, 0, 0, 0]
    for source, values in sorted(counts.items()):
        lines = len(files[source].read_text().splitlines())
        values.append(lines)
        print(f"{source:<22} {values[0]:6} {values[1]:8} {values[2]:8} {lines:6}")
        total = [a + b for a, b in zip(total, values)]
    print(f"{'Total':<22} {total[0]:6} {total[1]:8} {total[2]:8} {total[3]:6}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--summary", action="store_true")
    parser.add_argument("owners", nargs="*")
    args = parser.parse_args()
    rows = inventory(args.owners)
    if args.summary:
        summary(rows)
        sys.exit()
    for source, cls, name, writes, reads in rows:
        print(
            f"{source} {cls}.{name}  W {', '.join(sorted(writes)) or '-'}"
            f"  R {', '.join(sorted(reads)) or '-'}"
        )
