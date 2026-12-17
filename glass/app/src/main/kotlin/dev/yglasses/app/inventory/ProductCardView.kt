package dev.yglasses.app.inventory

import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import dev.yglasses.app.R
import dev.yglasses.app.databinding.InventoryCardBinding

/** Pinta una [ProductCard] en `inventory_card.xml`. No decide nada (eso es [InventoryScreen]). */
object ProductCardView {

    fun render(b: InventoryCardBinding, card: ProductCard?) {
        if (card == null) {
            b.root.visibility = View.GONE
            return
        }
        b.root.visibility = View.VISIBLE
        b.name.text = card.name
        b.reference.text = card.reference
        b.reference.visibility = if (card.reference.isEmpty()) View.GONE else View.VISIBLE
        b.location.text = card.location
        b.stock.text = card.stock
        b.stockNote.text = card.stockNote
        val stockColor = when (card.level) {
            StockLevel.OK -> R.color.hud_answer
            StockLevel.LOW -> R.color.inventory_stock_low
            StockLevel.OUT -> R.color.inventory_stock_out
        }
        b.stock.setTextColor(color(b, stockColor))
        b.stockNote.setTextColor(color(b, if (card.level == StockLevel.OK) R.color.hud_hint else stockColor))
        action(b, b.actionAdd, StockAction.ADD, "‹ ", "", card)
        action(b, b.actionRemove, StockAction.REMOVE, "", " ›", card)
    }

    private fun action(b: InventoryCardBinding, v: TextView, a: StockAction, pre: String, post: String, card: ProductCard) {
        val label = if (card.pending == a) a.pendingLabel else a.label
        v.text = "$pre$label$post"
        when (a) {
            card.selected -> {
                v.setBackgroundResource(R.drawable.inventory_action_selected)
                v.setTextColor(color(b, R.color.hud_background))
            }
            card.pending -> {
                v.setBackgroundResource(R.drawable.inventory_action_pending)
                v.setTextColor(color(b, R.color.inventory_action_selected))
            }
            else -> {
                v.background = null
                v.setTextColor(color(b, R.color.inventory_action_idle))
            }
        }
        // Mientras se envía un ajuste, el otro no se ofrece.
        v.visibility = if (card.pending != null && card.pending != a) View.INVISIBLE else View.VISIBLE
    }

    private fun color(b: InventoryCardBinding, res: Int) = ContextCompat.getColor(b.root.context, res)
}
