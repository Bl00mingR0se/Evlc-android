package org.videolan.vlc.gui.guide

import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.Fragment
import org.videolan.vlc.gui.addons.RiskNotice
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.videolan.tools.AppScope
import org.videolan.tools.Settings
import org.videolan.vlc.R
import org.videolan.vlc.database.MediaDatabase
import org.videolan.vlc.databinding.MrlPanelBinding
import org.videolan.vlc.gui.GuideActivity
import org.videolan.vlc.gui.SecondaryActivity
import org.videolan.vlc.guide.GuideLogos
import org.videolan.vlc.guide.GuideRepository
import org.videolan.vlc.mediadb.models.CustomGuide
import org.videolan.vlc.util.StreamTrust

/**
 * The "TV guides" part of the Streams screen: the custom guides as cards (logo and name).
 * While there is no guide only a small "Add a TV guide" row is shown, the header and the cards stay hidden.
 * A tap opens the channels of the guide, a long press offers to edit, reload or remove it.
 */
class GuidesSection(private val fragment: Fragment, private val binding: MrlPanelBinding) {

    private val context get() = fragment.requireContext()

    fun attach() {
        if (Settings.showTvUi) {
            binding.guidesContainer.visibility = View.GONE
            return
        }
        val adapter = GuideCardAdapter(fragment.viewLifecycleOwner.lifecycleScope, ::openGuide, ::showMenu)
        binding.guidesList.layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
        binding.guidesList.adapter = adapter
        val add = View.OnClickListener { showEditor(null) }
        binding.guidesAddFirst.setOnClickListener(add)
        binding.guidesAdd.setOnClickListener(add)
        MediaDatabase.getInstance(context).customGuideDao().observeAll().observe(fragment.viewLifecycleOwner) { guides ->
            adapter.submit(guides)
            val any = guides.isNotEmpty()
            binding.guidesAddFirst.visibility = if (any) View.GONE else View.VISIBLE
            binding.guidesHeader.visibility = if (any) View.VISIBLE else View.GONE
            binding.guidesList.visibility = if (any) View.VISIBLE else View.GONE
        }
    }

    private fun showEditor(guide: CustomGuide?) {
        // A guide comes from somebody else: the notice about the use at one's own risk comes first (once)
        RiskNotice.require(fragment.requireContext()) {
            GuideEditDialog.newInstance(guide).show(fragment.parentFragmentManager, GuideEditDialog.TAG)
        }
    }

    private fun openGuide(guide: CustomGuide) {
        RiskNotice.require(fragment.requireContext()) {
            context.startActivity(Intent(context, GuideActivity::class.java)
                    .putExtra(SecondaryActivity.KEY_FRAGMENT, SecondaryActivity.GUIDE_CHANNELS)
                    .putExtra(GuideChannelsFragment.KEY_GUIDE_ID, guide.id))
        }
    }

    private fun showMenu(anchor: View, guide: CustomGuide) {
        val popup = PopupMenu(anchor.context, anchor)
        popup.menu.add(0, MENU_EDIT, 0, R.string.guide_edit)
        popup.menu.add(0, MENU_RELOAD, 1, R.string.guide_refresh)
        popup.menu.add(0, MENU_REMOVE, 2, R.string.guide_remove)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_EDIT -> showEditor(guide)
                MENU_RELOAD -> {
                    GuideRepository.forget(context, guide.id)
                    Toast.makeText(context, R.string.guide_reload_scheduled, Toast.LENGTH_SHORT).show()
                }
                MENU_REMOVE -> confirmRemove(guide)
            }
            true
        }
        popup.show()
    }

    private fun confirmRemove(guide: CustomGuide) {
        val app = context.applicationContext
        AlertDialog.Builder(context)
                .setTitle(R.string.guide_remove)
                .setMessage(context.getString(R.string.guide_remove_confirm, guide.name))
                .setPositiveButton(R.string.remove) { _, _ ->
                    AppScope.launch(Dispatchers.IO) {
                        MediaDatabase.getInstance(app).customGuideDao().delete(guide.id)
                        GuideRepository.forget(app, guide.id)
                        // What was trusted for its source ("Remember for this source") is asked again if the source comes back
                        StreamTrust.forget(app, StreamTrust.sourceOf(guide.m3uUrl))
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
    }

    private companion object {
        const val MENU_EDIT = 1
        const val MENU_RELOAD = 2
        const val MENU_REMOVE = 3
    }
}

private class GuideCardAdapter(
        private val scope: CoroutineScope,
        private val onClick: (CustomGuide) -> Unit,
        private val onMenu: (View, CustomGuide) -> Unit
) : RecyclerView.Adapter<GuideCardAdapter.ViewHolder>() {

    private var guides: List<CustomGuide> = emptyList()

    fun submit(list: List<CustomGuide>) {
        guides = list
        notifyDataSetChanged()
    }

    override fun getItemCount() = guides.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.guide_card_item, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(guides[position])

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val logo: ImageView = view.findViewById(R.id.guide_logo)
        private val title: TextView = view.findViewById(R.id.guide_title)
        private var logoJob: Job? = null

        fun bind(guide: CustomGuide) {
            title.text = guide.name
            itemView.setOnClickListener { onClick(guide) }
            itemView.setOnLongClickListener {
                onMenu(it, guide)
                true
            }
            logoJob?.cancel()
            logo.setImageResource(R.drawable.ic_guide_logo_placeholder)
            val location = guide.logoUri ?: return
            logoJob = scope.launch {
                val bitmap = GuideLogos.load(itemView.context, location, 192)
                if (bitmap != null) logo.setImageBitmap(bitmap)
            }
        }
    }
}
