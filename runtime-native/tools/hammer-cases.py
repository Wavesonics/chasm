#!/usr/bin/env python3
"""Makes the benchmark's plugin cases: hammer-cases.py <hammer-plugins checkout> <output directory>.

Each is a built plugin with a request like the one Hammer sends for a novel, and its replies to the operations the plugin runs.
"""
import json
import random
import sys
import zipfile
from pathlib import Path

SCENES = 40
PARAGRAPHS = 28
PARAGRAPH_WORDS = 70
VOCABULARY = (
    "the a an of to in and but she he they it was were is had has have went walked looked said thought old small quiet house river "
    "door window morning night light their there your you could should would than then more less very really apple hour garden letter "
    "road city never always almost before after under over between who which that this these those ran saw took given Alice Hatter "
    "suddenly Zarquen vorlathin whispered cathedral labyrinthine peculiar extraordinary"
).split()

rng = random.Random(1)


def sentence():
    words = [rng.choice(VOCABULARY) for _ in range(rng.randint(4, 18))]
    words[0] = words[0].capitalize()
    text = " ".join(words) + rng.choice("...?!")
    return f"“{text}”" if rng.random() < 0.2 else text


def paragraph():
    text = []
    while sum(len(s.split()) for s in text) < PARAGRAPH_WORDS:
        text.append(sentence())
    return " ".join(text)


scenes = [[paragraph() for _ in range(PARAGRAPHS)] for _ in range(SCENES)]


def markdown(scene):
    return "\n\n".join(p.replace(" old ", " *old* ").replace(" night ", " **night** ") for p in scene)


def prose(scene):
    return [{"type": "paragraph", "spans": [{"text": p[:40]}, {"text": p[40:60], "italic": True}, {"text": p[60:]}]} for p in scene]


chapters = [scenes[at:at + 4] for at in range(0, SCENES, 4)]
tree = {"nodes": [
    {"id": 1000 + c, "name": f"Chapter {c + 1}", "kind": "group", "wordCount": 0, "children": [
        {"id": c * 4 + s + 1, "name": f"Scene {c * 4 + s + 1}", "kind": "scene", "wordCount": 2000, "children": []}
        for s in range(len(chapter))]}
    for c, chapter in enumerate(chapters)]}
people = [{"id": 2001, "name": "Zarquon", "type": "person", "aliases": ["Al"]}, {"id": 2002, "name": "Vorlathin", "type": "person", "aliases": []}]
project = {
    "project.info": {"name": "Wonderland", "projectId": "p", "language": "en"},
    "scene.tree": tree,
    "entry.list": {"entries": people},
    **{f"scene.read-{i + 1}": {"id": i + 1, "name": f"Scene {i + 1}", "markdown": markdown(s), "wordCount": 2000} for i, s in enumerate(scenes)},
    **{f"entry.read-{p['id']}": {**p, "text": "Curious.", "tags": [], "hasImage": False, "referencedBy": list(range(1, SCENES + 1))} for p in people},
}


def export(format, key, convert, settings):
    return {"format": format, "projectName": "Wonderland", "language": "en", "topLevelAsChapters": True, "settings": settings,
            "chapters": [{"name": f"Chapter {i + 1}", key: [convert(s) for s in chapter]} for i, chapter in enumerate(chapters)]}


def action(id, button=None, input=None, state=None):
    return {"action": id, "project": "Wonderland", "settings": {}, "input": input or {}, "context": {"place": "project"},
            "button": button, "state": state, "resumed": False, "locale": "en"}



def diagnose(kind):
    return {"diagnostics": kind, "language": "en-US", "project": "Wonderland", "settings": {}, "paragraphs": sum(scenes, [])}


operations = {"operations": [
    {"name": f"thing.op{i}", "description": "Reads a thing of the project, such as a scene. " * 3, "access": "read", "scope": "content",
     "input": {"type": "object", "properties": {"project": {"type": "string"}, "id": {"type": "integer"}}, "required": ["project", "id"]}}
    for i in range(80)]}
tools_list = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
cases = {
    "ao3": ("export", export("ao3.txt", "prose", prose, {}), {}),
    "bare-markdown": ("export", export("bare-markdown.md", "scenes", markdown, {}), {}),
    "plaintext": ("export", export("plaintext.txt", "prose", prose, {}), {}),
    "reading-level": ("action", action("report", "run", {"scenes": []}), project),
    "style": ("action", action("report", "run", {"scenes": []}), project),
    "first-meeting": ("action", action("meet", "find", {"a": {"kind": "entry", "id": 2001}, "b": {"kind": "entry", "id": 2002}}), project),
    "character-interview": ("action", action("interview", None, {"to": "new", "name": "Alice"}), project),
    "fantasy-names": ("action", action("names", None, {"style": "elvish", "gender": "any", "count": 8, "bynames": True}), project),
    "scifi-names": ("action", action("characters", None, {"style": "harsh", "count": 8, "long": True}), project),
    "real-names": ("action", action("names", None, {"culture": "american", "era": "any", "gender": "any", "rarity": "typical", "count": 8, "surnames": True}), project),
    "mcp": ("command", {"command": "mcp", "args": [], "line": tools_list, "settings": {}, "locale": "en"}, {"ops.list": operations}),
    "simple-grammar": ("diagnose", diagnose("grammar"), {}),
    "name-checker": ("diagnose", diagnose("names"), project),
    "harper-grammar": ("diagnose", {**diagnose("grammar"), "paragraphs": scenes[0][:12]}, {}),
}

plugins, output = map(Path, sys.argv[1:])
for name, (entry, request, replies) in cases.items():
    case = output / name
    with zipfile.ZipFile(plugins / name / "build" / f"{name}.hammerplugin") as package:
        package.extractall(case)
    (case / "replies").mkdir(exist_ok=True)
    (case / "export").write_text(entry)
    (case / "input").write_text(json.dumps(request, ensure_ascii=False, separators=(",", ":")), "utf-8")
    for operation, reply in replies.items():
        (case / "replies" / f"{operation}.json").write_text(json.dumps({"output": reply}, ensure_ascii=False), "utf-8")
