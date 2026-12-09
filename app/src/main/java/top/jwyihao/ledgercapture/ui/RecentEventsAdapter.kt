package top.jwyihao.ledgercapture.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import top.jwyihao.ledgercapture.data.EventStatus
import top.jwyihao.ledgercapture.data.PendingRawEventEntity
import top.jwyihao.ledgercapture.databinding.ItemRawEventBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecentEventsAdapter(
    private val onClick: (PendingRawEventEntity) -> Unit,
) : RecyclerView.Adapter<RecentEventsAdapter.ViewHolder>() {

    private val items = mutableListOf<PendingRawEventEntity>()
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun submitList(newItems: List<PendingRawEventEntity>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemRawEventBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val wallet = if (item.appPkg == "com.tencent.mm") "微信支付" else "支付宝"
        val status = when (item.status) {
            EventStatus.SENT -> "已送达"
            EventStatus.DUPLICATE -> "服务端已有记录"
            else -> "待上报"
        }
        holder.binding.tvEventTitle.text = "$wallet · $status"
        val ts = timeFmt.format(Date(item.capturedAtMs))
        holder.binding.tvEventSubtitle.text = "$ts · #${item.eventHash.take(12)}"
        holder.binding.tvEventPreview.text = item.rawPayload.replace('\n', ' ').take(180)
        holder.binding.root.setOnClickListener { onClick(item) }
    }

    class ViewHolder(val binding: ItemRawEventBinding) : RecyclerView.ViewHolder(binding.root)
}
