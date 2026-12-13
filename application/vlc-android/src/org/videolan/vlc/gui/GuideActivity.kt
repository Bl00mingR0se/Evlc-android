package org.videolan.vlc.gui

/**
 * The screen of a guide ([org.videolan.vlc.gui.guide.GuideChannelsFragment]). It is the same as every other screen of this kind
 * ([SecondaryActivity]) except that the manifest keeps it in landscape, the way that a TV guide needs its hours across the
 * screen: it turns the screen when it opens, also when the phone has its rotation locked, and then follows the sensor between
 * the two landscape directions (it never goes to portrait). The screen before it comes back as it was when this one closes.
 *
 * The toolbar stays where it is instead of scrolling away: the guide has the details of the selected show along its bottom edge,
 * and a content that makes room for a scrolling toolbar reaches below the bottom of the screen by as much as the toolbar takes.
 */
class GuideActivity : SecondaryActivity() {

    override val toolbarCanScroll: Boolean
        get() = false
}
