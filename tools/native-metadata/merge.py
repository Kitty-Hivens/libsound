#!/usr/bin/env python3
"""Turn tracing-agent output into one jar's reachability metadata.

The agent records whatever the run touched, which is this library plus the
harness that started it: Gradle's worker, JUnit, kotest, the logging binding the
check programs use. None of that belongs in a published jar, and a consumer's
image would be built with its own anyway. So what this keeps is what the jar is
answerable for.

    reflection    types the jar itself contains, plus the JDK entries the
                  JavaSound fallback needs, each behind a typeReached condition
                  so a consumer that never reaches the fallback never pulls the
                  JDK's audio stack in
    foreign       every downcall shape, every upcall signature, and the direct
                  upcall entries whose target is in this jar
    resources     an allowlist, because everything else recorded here came from
                  the harness

Ownership is read out of the jar rather than guessed from package names: a test
class and a published one share a package, and only one of them ships.

Two jars recording the same downcall shape both keep it, and that is deliberate.
A shape is erased to its parameter kinds, so the common ones belong to several
modules at once, and the alternative was to hand each shape to one jar and let
the others rely on it being there. That makes every jar's image depend on another
jar's metadata file, which is a dependency nothing checks and which breaks
quietly: a shape dropped from the bus module would take an audio image down on a
path that has nothing to do with the bus. A duplicate entry costs an image
nothing, so each jar carries everything its own runs recorded.

Usage:

    tools/native-metadata/merge.py \\
        --jar libsound-audio/build/libs/libsound-audio-<version>.jar \\
        --agent libsound-audio/build/native-agent/libsound-audio-check \\
        --agent libsound-audio/build/native-agent/libsound-audio-suites \\
        --javasound \\
        --out libsound-audio/src/main/resources/META-INF/native-image/dev.hivens/libsound-audio/reachability-metadata.json
"""

from __future__ import annotations

import argparse
import json
import sys
import zipfile
from pathlib import Path

# The JDK's own JNI entries behind the JavaSound fallback, which the agent
# records as a flat list beside ours. Kept by prefix rather than by name: the set
# differs between JDK builds, and a name list would quietly drop whatever a newer
# one added.
JAVASOUND_TYPE_PREFIXES = ("com.sun.media.sound.", "javax.sound.")

# Recorded beside them, and not obviously JavaSound's from the name. It is the
# JDK's audio code reading a system property through JNI.
JAVASOUND_TYPES = ("java.lang.Boolean",)

# What the fallback needs to find a mixer at all. Everything else the agent put
# under resources came from the harness.
JAVASOUND_RESOURCES = ("META-INF/services/javax.sound.sampled.spi.MixerProvider",)

# The type whose reachability brings the fallback with it. A consumer that never
# touches it gets none of the entries above.
JAVASOUND_CONDITION = "dev.hivens.libsound.audio.javasound.JavaSoundBackend"


def owned_types(jars: list[Path]) -> set[str]:
    """Every class these jars contain, as a reachability metadata type name."""
    types: set[str] = set()
    for jar in jars:
        with zipfile.ZipFile(jar) as archive:
            for entry in archive.namelist():
                if entry.endswith(".class"):
                    types.add(entry[: -len(".class")].replace("/", "."))
    return types


def load(agent_dir: Path) -> dict:
    path = agent_dir / "reachability-metadata.json"
    if not path.exists():
        sys.exit(f"{path} does not exist. Record it first with a nativeAgent task.")
    return json.loads(path.read_text())


def canonical(entry: object) -> str:
    """A stable key for de-duplicating and sorting, whatever shape the entry is."""
    return json.dumps(entry, sort_keys=True)


def absorb(into: dict[str, dict], entry: dict) -> None:
    """Add a reflection entry, folding it into the one for its type if there is one.

    Two runs that reach the same class by different paths each record the
    members that run needed, so the same type arrives twice with different method
    lists. A native image unions them anyway, and a file that says a type twice
    is a file nobody can read: the one a reader wants says each type once, with
    everything the library asks of it.
    """
    key = canonical({"type": entry["type"], "condition": entry.get("condition")})
    existing = into.get(key)
    if existing is None:
        into[key] = dict(entry)
        return
    for section in ("methods", "fields"):
        members = {canonical(member): member for member in existing.get(section, [])}
        members.update({canonical(member): member for member in entry.get(section, [])})
        if members:
            existing[section] = [members[name] for name in sorted(members)]
    # A flag set by either run stays set: it says the type is reached that way,
    # and the run that did not reach it that way says nothing about it.
    for flag in ("jniAccessible", "allDeclaredFields", "allDeclaredMethods", "unsafeAllocated"):
        if entry.get(flag):
            existing[flag] = True


def merge(recordings: list[dict], owned: set[str], javasound: bool) -> dict:
    reflection: dict[str, dict] = {}
    downcalls: dict[str, object] = {}
    upcalls: dict[str, object] = {}
    generic_upcalls: dict[str, object] = {}
    resources: dict[str, object] = {}

    for recorded in recordings:
        for entry in recorded.get("reflection", []):
            kind = entry.get("type")
            if not isinstance(kind, str):
                # A proxy registration, which only the harness makes here.
                continue
            if kind in owned:
                absorb(reflection, entry)
            elif javasound and (
                kind.startswith(JAVASOUND_TYPE_PREFIXES) or kind in JAVASOUND_TYPES
            ):
                absorb(reflection, dict(entry, condition={"typeReached": JAVASOUND_CONDITION}))

        foreign = recorded.get("foreign", {})
        for shape in foreign.get("downcalls", []):
            downcalls[canonical(shape)] = shape
        for shape in foreign.get("directUpcalls", []):
            if shape.get("class") in owned:
                upcalls[canonical(shape)] = shape
                # And the same signature without the target, because that is
                # what the runtime actually asks for. Every stub here is made
                # from a handle bound to an instance, so the upcall is performed
                # through the generic path and not the direct one, whatever the
                # agent recorded: an image built on the direct entries alone
                # refused each of them with "Cannot perform upcall with leaf
                # type", measured on a community build, while an Oracle build of
                # the same release took them. The direct entries stay, since
                # what they buy where they do apply is a faster call.
                generic = {
                    "returnType": shape["returnType"],
                    "parameterTypes": shape["parameterTypes"],
                }
                generic_upcalls[canonical(generic)] = generic
        for shape in foreign.get("upcalls", []):
            generic_upcalls[canonical(shape)] = shape

        if javasound:
            for entry in recorded.get("resources", []):
                if entry.get("glob") in JAVASOUND_RESOURCES:
                    resources[canonical(entry)] = dict(
                        entry, condition={"typeReached": JAVASOUND_CONDITION}
                    )

    def ordered(by_key: dict[str, object]) -> list[object]:
        return [by_key[key] for key in sorted(by_key)]

    merged: dict[str, object] = {}
    if reflection:
        merged["reflection"] = ordered(reflection)
    if resources:
        merged["resources"] = ordered(resources)
    foreign_section: dict[str, object] = {}
    if downcalls:
        foreign_section["downcalls"] = ordered(downcalls)
    if generic_upcalls:
        foreign_section["upcalls"] = ordered(generic_upcalls)
    if upcalls:
        foreign_section["directUpcalls"] = ordered(upcalls)
    if foreign_section:
        merged["foreign"] = foreign_section
    return merged


def render(merged: dict) -> str:
    """One entry per line, which is what makes a diff of this file readable.

    `json.dumps(indent=2)` spreads a downcall shape over eight lines, so a shape
    added or dropped shows up as a block rather than as a line and a file of
    fifty shapes is five hundred lines of punctuation. Each entry is written
    compactly instead, and the sections around them are not.
    """
    lines = ["{"]
    sections = [(name, value) for name, value in merged.items() if name != "foreign"]
    foreign = merged.get("foreign")

    def section(name: str, entries: list, indent: str, last: bool) -> None:
        lines.append(f'{indent}"{name}": [')
        for position, entry in enumerate(entries):
            comma = "" if position == len(entries) - 1 else ","
            lines.append(f"{indent}  {json.dumps(entry)}{comma}")
        lines.append(f"{indent}]" + ("" if last else ","))

    for position, (name, value) in enumerate(sections):
        section(name, value, "  ", last=foreign is None and position == len(sections) - 1)
    if foreign is not None:
        lines.append('  "foreign": {')
        names = list(foreign)
        for position, name in enumerate(names):
            section(name, foreign[name], "    ", last=position == len(names) - 1)
        lines.append("  }")
    lines.append("}")
    return "\n".join(lines) + "\n"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, action="append", required=True,
                        help="a jar whose classes this metadata is answerable for")
    parser.add_argument("--agent", type=Path, action="append", required=True,
                        help="a directory a nativeAgent task wrote")
    parser.add_argument("--javasound", action="store_true",
                        help="keep the JDK entries the JavaSound fallback needs")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()

    merged = merge(
        [load(directory) for directory in args.agent],
        owned_types(args.jar),
        args.javasound,
    )

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(render(merged))

    counts = {
        "reflection": len(merged.get("reflection", [])),
        "resources": len(merged.get("resources", [])),
        "downcalls": len(merged.get("foreign", {}).get("downcalls", [])),
        "upcalls": len(merged.get("foreign", {}).get("upcalls", [])),
        "direct upcalls": len(merged.get("foreign", {}).get("directUpcalls", [])),
    }
    print(f"{args.out}: " + ", ".join(f"{name} {count}" for name, count in counts.items()))


if __name__ == "__main__":
    main()
