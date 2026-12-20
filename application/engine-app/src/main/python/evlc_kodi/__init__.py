# EVLC: add-on engine (branch py-spike). The Kodi shim. The modules that add-ons import (xbmc, xbmcgui, xbmcplugin, xbmcaddon, xbmcvfs,
# xbmcdrm) sit next to this package and call into it. Python only runs the dynamic part of an add-on; what comes back is plain data
# (the "IR", see AddonIr.kt in the main app) that the app checks again before it uses any of it.
