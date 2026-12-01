// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.main

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.Log
import com.metallic.chiaki.common.QpStyle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.widget.PopupMenu
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.metallic.chiaki.R
import com.metallic.chiaki.common.DiscoveredDisplayHost
import com.metallic.chiaki.common.DisplayHost
import com.metallic.chiaki.common.ManualDisplayHost
import com.metallic.chiaki.common.ext.inflate
import com.metallic.chiaki.databinding.ItemDisplayHostBinding
import com.metallic.chiaki.lib.DiscoveryHost

class DisplayHostDiffCallback(val old: List<DisplayHost>, val new: List<DisplayHost>): DiffUtil.Callback()
{
	override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int) = (old[oldItemPosition] == new[newItemPosition])
	override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int) = (old[oldItemPosition] == new[newItemPosition])
	override fun getOldListSize() = old.size
	override fun getNewListSize() = new.size
}

class DisplayHostRecyclerViewAdapter(
	val clickCallback: (DisplayHost) -> Unit,
	val wakeupCallback: (DisplayHost) -> Unit,
	val editCallback: (DisplayHost) -> Unit,
	val deleteCallback: (DisplayHost) -> Unit
): RecyclerView.Adapter<DisplayHostRecyclerViewAdapter.ViewHolder>()
{
	var hosts: List<DisplayHost> = listOf()
		set(value)
		{
			val diff = DiffUtil.calculateDiff(DisplayHostDiffCallback(field, value))
			field = value
			diff.dispatchUpdatesTo(this)
		}

	class ViewHolder(val binding: ItemDisplayHostBinding): RecyclerView.ViewHolder(binding.root)

	override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder
	{
		val binding = ItemDisplayHostBinding.inflate(LayoutInflater.from(parent.context), parent, false)
		// Quest Play: tarjeta del rediseño. Borde blanco cuando el mando la señala o la cruceta la enfoca.
		val c = parent.context
		val fonts = QpStyle.ps(c)
		binding.root.background = QpStyle.selectable(c, 20, Color.argb(30, 255, 255, 255), Color.argb(70, 255, 255, 255))
		QpStyle.pointable(binding.root, scale = 1.03f)
		binding.menuButton.background = QpStyle.selectable(c, 26, Color.TRANSPARENT)
		QpStyle.pointable(binding.menuButton, lift = false, scale = 1.1f)
		binding.nameTextView.typeface = fonts.light
		binding.statusTextView.typeface = fonts.strong
		binding.hostTextView.typeface = fonts.regular
		binding.idTextView.typeface = fonts.regular
		binding.bottomInfoTextView.typeface = fonts.regular
		return ViewHolder(binding)
	}

	private fun status(binding: ItemDisplayHostBinding, text: String, color: Int)
	{
		binding.statusTextView.text = text
		binding.statusTextView.background = GradientDrawable().apply {
			cornerRadius = QpStyle.dp(binding.root.context, 99)
			setColor(Color.argb(46, Color.red(color), Color.green(color), Color.blue(color)))
			setStroke(QpStyle.dp(binding.root.context, 1).toInt(), color)
		}
		binding.statusTextView.setTextColor(color)
	}

	override fun getItemCount() = hosts.count()

	override fun onBindViewHolder(holder: ViewHolder, position: Int)
	{
		val context = holder.itemView.context
		val host = hosts[position]
		holder.binding.also {
			it.nameTextView.text = host.name
			it.hostTextView.text = context.getString(R.string.display_host_host, host.host)
			val id = host.id
			it.idTextView.text =
				if(id != null)
					context.getString(
						if(host.isRegistered)
							R.string.display_host_id_registered
						else
							R.string.display_host_id_unregistered,
						id)
				else
					""
			it.bottomInfoTextView.text = (host as? DiscoveredDisplayHost)?.discoveredHost?.let { discoveredHost ->
				if(discoveredHost.runningAppName != null || discoveredHost.runningAppTitleid != null)
					context.getString(R.string.display_host_app_title_id, discoveredHost.runningAppName ?: "", discoveredHost.runningAppTitleid ?: "")
				else
					""
			} ?: ""
			it.discoveredIndicatorLayout.visibility = View.GONE
			// Quest Play: foto real de la PS5; la PS4 conserva el dibujo de chiaki en blanco.
			if(host.isPS5)
			{
				it.stateIndicatorImageView.setImageResource(R.drawable.home_ps5)
				it.stateIndicatorImageView.clearColorFilter()
			}
			else
			{
				it.stateIndicatorImageView.setImageResource(R.drawable.ic_console)
				it.stateIndicatorImageView.setColorFilter(Color.WHITE)
			}
			val state = (host as? DiscoveredDisplayHost)?.discoveredHost?.state
			it.stateIndicatorImageView.alpha = if(state == DiscoveryHost.State.READY) 1f else 0.8f
			when
			{
				!host.isRegistered -> status(it, "Sin registrar · pulsa para registrarla", Color.rgb(255, 255, 255))
				state == DiscoveryHost.State.READY -> status(it, "Encendida", Color.rgb(110, 231, 160))
				state == DiscoveryHost.State.STANDBY -> status(it, "En reposo", Color.rgb(255, 196, 92))
				else -> status(it, "No encontrada en la red", Color.rgb(170, 186, 214))
			}
			it.root.setOnClickListener { clickCallback(host) }

			val canWakeup = host.registeredHost != null
			val canEditDelete = host is ManualDisplayHost
			if(canWakeup || canEditDelete)
			{
				it.menuButton.isVisible = true
				it.menuButton.setOnClickListener { _ ->
					val menu = PopupMenu(context, it.menuButton)
					menu.menuInflater.inflate(R.menu.display_host, menu.menu)
					menu.menu.findItem(R.id.action_wakeup).isVisible = canWakeup
					menu.menu.findItem(R.id.action_edit).isVisible = canEditDelete
					menu.menu.findItem(R.id.action_delete).isVisible = canEditDelete
					menu.setOnMenuItemClickListener { menuItem ->
						when(menuItem.itemId)
						{
							R.id.action_wakeup -> wakeupCallback(host)
							R.id.action_edit -> editCallback(host)
							R.id.action_delete -> deleteCallback(host)
							else -> return@setOnMenuItemClickListener false
						}
						true
					}
					menu.show()
				}
			}
			else
			{
				it.menuButton.isGone = true
				it.menuButton.setOnClickListener(null)
			}
		}
	}
}