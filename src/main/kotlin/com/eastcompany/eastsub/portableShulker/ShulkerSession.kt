package com.eastcompany.eastsub.portableShulker

import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import java.util.UUID

/**
 * 手持ちシュルカーボックスを開いている 1 回分の状態。
 * 仮想インベントリの InventoryHolder を兼ねる。
 *
 * @param playerId 開いているプレイヤー
 * @param sessionId 元アイテムの PDC に付けた一時 UUID
 * @param slot 開いたときの元アイテムのスロット番号（プレイヤーインベントリ内）
 */
class ShulkerSession(
    val playerId: UUID,
    val sessionId: UUID,
    val slot: Int,
    title: Component,
) : InventoryHolder {

    private val inventory: Inventory = Bukkit.createInventory(this, SIZE, title)

    /** 変更保存の予約が入っているか（同じ tick の多重予約を防ぐ） */
    var saveScheduled = false

    override fun getInventory(): Inventory = inventory

    companion object {
        const val SIZE = 27
    }
}
