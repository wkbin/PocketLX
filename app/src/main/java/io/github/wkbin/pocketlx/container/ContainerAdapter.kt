package io.github.wkbin.pocketlx.container

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import io.github.wkbin.pocketlx.R

class ContainerAdapter(
    private val onCardClick: (LinuxContainer) -> Unit,
    private val onActionClick: (LinuxContainer) -> Unit
) : RecyclerView.Adapter<ContainerAdapter.VH>() {

    private var items: List<LinuxContainer> = emptyList()

    var isGridMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    fun submitList(newItems: List<LinuxContainer>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_container_card, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val card: MaterialCardView = view.findViewById(R.id.cardContainer)
        private val ivThumb: ImageView = view.findViewById(R.id.ivPreviewThumb)
        private val viewDock: View = view.findViewById(R.id.viewPreviewDock)
        private val tvBadge: TextView = view.findViewById(R.id.tvPreviewBadge)
        private val tvName: TextView = view.findViewById(R.id.tvContainerName)
        private val viewDot: View = view.findViewById(R.id.viewStatusDot)
        private val tvMeta: TextView = view.findViewById(R.id.tvContainerMeta)
        private val btnAction: MaterialButton = view.findViewById(R.id.btnContainerAction)

        fun bind(item: LinuxContainer) {
            val ctx = itemView.context
            val running = ContainerRuntimeManager.isRunning(item.id)
            ContainerPreviewHelper.bindPreview(ctx, item, ivThumb, tvBadge, viewDock)

            tvName.text = item.name
            val statusWord = if (running) {
                ctx.getString(R.string.hub_status_running)
            } else {
                ctx.getString(R.string.hub_status_stopped)
            }
            tvMeta.minLines = if (isGridMode) 2 else 1
            tvMeta.text = "$statusWord · ${item.localizedSubtitle(ctx)}"

            if (running) {
                viewDot.visibility = View.VISIBLE
                viewDot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ContextCompat.getColor(ctx, R.color.accent_green))
                }
                btnAction.text = if (item.hasDesktop()) {
                    ctx.getString(R.string.hub_action_enter)
                } else {
                    ctx.getString(R.string.hub_action_shell)
                }
                btnAction.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.accent_cyan))
                btnAction.setTextColor(ContextCompat.getColor(ctx, R.color.m3_on_primary_pill))
                btnAction.iconTint =
                    ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.m3_on_primary_pill))
            } else {
                viewDot.visibility = View.GONE
                btnAction.text = if (item.hasDesktop()) {
                    ctx.getString(R.string.hub_action_start)
                } else {
                    ctx.getString(R.string.hub_action_shell)
                }
                btnAction.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.m3_primary_pill))
                btnAction.setTextColor(ContextCompat.getColor(ctx, R.color.m3_on_primary_pill))
                btnAction.iconTint =
                    ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.m3_on_primary_pill))
            }

            card.setOnClickListener { onCardClick(item) }
            btnAction.setOnClickListener { onActionClick(item) }
        }
    }
}
