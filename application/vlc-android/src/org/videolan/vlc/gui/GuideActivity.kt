package org.videolan.vlc.gui

/**
 * The screen of a guide ([org.videolan.vlc.gui.guide.GuideChannelsFragment]). It is the same as every other screen of this kind
 * ([SecondaryActivity]) except that the manifest keeps it in landscape, the way that a TV guide needs its hours across the
 * screen: it turns the screen when it opens, also when the phone has its rotation locked, and then follows the sensor between
 * the two landscape directions (it never goes to portrait). The screen before it comes back as it was when this one closes.
 */
class GuideActivity : SecondaryActivity()
