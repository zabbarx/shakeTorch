package com.example.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ItemConsoleLogBinding

class ConsoleLogAdapter : ListAdapter<String, ConsoleLogAdapter.LogViewHolder>(DiffCallback) {

  override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LogViewHolder {
    val binding = ItemConsoleLogBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    return LogViewHolder(binding)
  }

  override fun onBindViewHolder(holder: LogViewHolder, position: Int) {
    holder.binding.tvLogLine.text = getItem(position)
  }

  class LogViewHolder(val binding: ItemConsoleLogBinding) : RecyclerView.ViewHolder(binding.root)

  private object DiffCallback : DiffUtil.ItemCallback<String>() {
    override fun areItemsTheSame(oldItem: String, newItem: String): Boolean = oldItem == newItem
    override fun areContentsTheSame(oldItem: String, newItem: String): Boolean = oldItem == newItem
  }
}
