#!/usr/bin/env python3
"""EVLC: add-on engine. Which Kodi API names does an add-on use, and does the shim define them?

The add-on is only PARSED (ast.parse): none of its code is run. The shim modules (application/engine-app/src/main/python) are ours and
are imported to see what they define.

  python3 -I application/engine-app/tools/kodi_api_coverage.py <add-on folder> [<add-on folder> ...]  [--shim <folder>]  [--list]

Reports names used as module.name (xbmcgui.ListItem), names imported with "from xbmc import name", and methods called on objects that
were made by a Kodi class in the same file (dialog = xbmcgui.Dialog(); dialog.select(...)). Exit code 1 when something is missing.
"""
import ast
import importlib
import os
import sys

KODI_MODULES = ("xbmc", "xbmcgui", "xbmcplugin", "xbmcaddon", "xbmcvfs", "xbmcdrm")


def python_files(folder):
    for base, dirs, files in os.walk(folder):
        dirs[:] = [d for d in dirs if d not in (".git", "__pycache__")]
        for name in sorted(files):
            if name.endswith(".py"):
                yield os.path.join(base, name)


class Collector(ast.NodeVisitor):
    def __init__(self):
        self.names = {}      # "xbmcgui.ListItem" -> set of files
        self.methods = {}    # "xbmcgui.Dialog.select" -> set of files
        self.aliases = {}    # local alias -> kodi module name
        self.imported = {}   # local name -> "xbmcgui.ListItem"
        self.objects = {}    # variable text ("dialog", "self.dialog") -> "xbmcgui.Dialog"
        self.file = ""

    def use(self, table, key):
        table.setdefault(key, set()).add(self.file)

    def visit_Import(self, node):
        for a in node.names:
            if a.name in KODI_MODULES:
                self.aliases[a.asname or a.name] = a.name

    def visit_ImportFrom(self, node):
        if node.module in KODI_MODULES:
            for a in node.names:
                if a.name == "*":
                    self.use(self.names, node.module + ".*")
                    continue
                full = node.module + "." + a.name
                self.imported[a.asname or a.name] = full
                self.use(self.names, full)

    @staticmethod
    def text(node):
        if isinstance(node, ast.Name):
            return node.id
        if isinstance(node, ast.Attribute):
            base = Collector.text(node.value)
            return base + "." + node.attr if base else None
        return None

    def kodi_class_of(self, node):
        """For the call xbmcgui.Dialog(...) or Dialog(...) (imported by name): "xbmcgui.Dialog". Only a name that starts with a capital is a
        class (xbmc.getInfoLabel(...) is a function: what it returns is not a Kodi object). item.getVideoInfoTag() gives an InfoTagVideo."""
        if isinstance(node, ast.Call):
            f = node.func
            if isinstance(f, ast.Attribute) and isinstance(f.value, ast.Name) and f.value.id in self.aliases and f.attr[:1].isupper():
                return self.aliases[f.value.id] + "." + f.attr
            if isinstance(f, ast.Name) and f.id in self.imported and f.id[:1].isupper():
                return self.imported[f.id]
            if isinstance(f, ast.Attribute) and f.attr == "getVideoInfoTag":
                return "xbmc.InfoTagVideo"
            if isinstance(f, ast.Attribute) and f.attr == "getMusicInfoTag":
                return "xbmc.InfoTagMusic"
        return None

    def visit_Assign(self, node):
        cls = self.kodi_class_of(node.value)
        if cls:
            for t in node.targets:
                key = self.text(t)
                if key:
                    self.objects[key] = cls
        self.generic_visit(node)

    def visit_Attribute(self, node):
        if isinstance(node.value, ast.Name) and node.value.id in self.aliases:
            self.use(self.names, self.aliases[node.value.id] + "." + node.attr)
        else:
            cls = self.kodi_class_of(node.value)
            if cls is None:
                key = self.text(node.value)
                cls = self.objects.get(key) if key else None
            if cls:
                self.use(self.methods, cls + "." + node.attr)
        self.generic_visit(node)

    def visit_Name(self, node):
        if node.id in self.imported and isinstance(node.ctx, ast.Load):
            pass  # already counted at the import


def collect(folders):
    c = Collector()
    parsed = 0
    broken = []
    for folder in folders:
        for path in python_files(folder):
            c.file = os.path.relpath(path, folder)
            c.aliases, c.imported, c.objects = {}, {}, {}
            try:
                with open(path, "rb") as f:
                    tree = ast.parse(f.read(), filename=path)
            except (SyntaxError, ValueError) as e:
                broken.append(f"{path}: {e}")
                continue
            parsed += 1
            # two passes: the first learns which variables hold Kodi objects (even when used before the assignment in the file)
            c.visit(tree)
            c.visit(tree)
    return c, parsed, broken


def main(argv):
    shim = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "src", "main", "python")
    folders, listing = [], False
    i = 0
    while i < len(argv):
        if argv[i] == "--shim":
            shim = argv[i + 1]
            i += 2
            continue
        if argv[i] == "--list":
            listing = True
        else:
            folders.append(argv[i])
        i += 1
    if not folders:
        print(__doc__)
        return 2
    sys.path.insert(0, os.path.abspath(shim))
    c, parsed, broken = collect(folders)
    print(f"parsed {parsed} Python files ({len(broken)} could not be parsed); {len(c.names)} module names, {len(c.methods)} methods on Kodi objects")
    for b in broken:
        print("  not parsed:", b)
    missing_names, missing_methods = [], []
    modules = {}
    for key in sorted(c.names):
        mod, _, name = key.partition(".")
        if name == "*":
            continue
        if mod not in modules:
            try:
                modules[mod] = importlib.import_module(mod)
            except Exception as e:  # the shim itself failed to import
                modules[mod] = e
        m = modules[mod]
        if isinstance(m, Exception) or not hasattr(m, name):
            missing_names.append(key)
    for key in sorted(c.methods):
        mod, cls, name = key.split(".", 2)
        m = modules.get(mod)
        if m is None:
            try:
                m = modules[mod] = importlib.import_module(mod)
            except Exception as e:
                m = modules[mod] = e
        klass = None if isinstance(m, Exception) else getattr(m, cls, None)
        if klass is None:
            continue  # the class itself is reported above
        if not hasattr(klass, name):
            missing_methods.append(key)
    if listing:
        for key in sorted(c.names):
            print("  name   ", key, "x", len(c.names[key]), "file(s)")
        for key in sorted(c.methods):
            print("  method ", key, "x", len(c.methods[key]), "file(s)")
    print(f"missing names:   {len(missing_names)}")
    for key in missing_names:
        print("  ", key, "(" + ", ".join(sorted(c.names[key])[:3]) + ")")
    print(f"missing methods: {len(missing_methods)}")
    for key in missing_methods:
        print("  ", key, "(" + ", ".join(sorted(c.methods[key])[:3]) + ")")
    return 1 if (missing_names or missing_methods) else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
