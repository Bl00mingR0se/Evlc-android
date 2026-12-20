import os
import sys
import traceback
import xml.etree.ElementTree as ET
import kodi_shim


def _find_entrypoint(addon_dir):
    xml_path = os.path.join(addon_dir, "addon.xml")
    if os.path.isfile(xml_path):
        try:
            root = ET.parse(xml_path).getroot()
            for ext in root.findall("extension"):
                point = ext.attrib.get("point", "")
                if point in ("xbmc.python.pluginsource", "xbmc.python.script"):
                    lib = ext.attrib.get("library") or ext.text
                    if lib:
                        candidate = os.path.join(addon_dir, lib.strip().replace("/", os.sep))
                        if os.path.isfile(candidate):
                            return candidate
        except ET.ParseError:
            pass
    fallback = os.path.join(addon_dir, "default.py")
    return fallback if os.path.isfile(fallback) else None


def probe_addon_bundle(addon_id, addon_dir, data_dir, opts=None):
    opts = dict(opts) if opts is not None else {}
    settings_json = opts.get("settings_json")
    handle = opts.get("handle", -1)
    query = opts.get("query", "")
    addons_root = opts.get("addons_root")

    state = kodi_shim.install_shim(
        addon_id, addon_dir, data_dir, settings_json, addons_root=addons_root
    )
    entry = _find_entrypoint(addon_dir)
    if not entry:
        return f"MISSING entrypoint in {addon_dir}"

    old_argv = sys.argv[:]
    sys.argv = [entry, str(handle), query]
    try:
        globals_ns = {"__name__": "__main__", "__file__": entry}
        with open(entry, "r", encoding="utf-8") as f:
            code = compile(f.read(), entry, "exec")
        exec(code, globals_ns)
        return f"OK entry={os.path.basename(entry)} items={len(state['items'])} resolved={state['resolved']}"
    except Exception:
        return traceback.format_exc()
    finally:
        sys.argv = old_argv
