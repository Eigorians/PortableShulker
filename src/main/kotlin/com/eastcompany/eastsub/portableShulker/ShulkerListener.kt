package com.eastcompany.eastsub.portableShulker

import io.papermc.paper.event.player.PlayerItemFrameChangeEvent
import io.papermc.paper.event.player.PlayerPickItemEvent
import org.bukkit.GameMode
import org.bukkit.entity.Player
import org.bukkit.event.Cancellable
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.entity.PlayerLeashEntityEvent
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.player.PlayerArmorStandManipulateEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketEntityEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerInteractAtEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerItemHeldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerShearEntityEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.PlayerInventory

/**
 * 操作を止める処理は HIGHEST で行い、他プラグインがキャンセルを取り消しにくくしている。
 */
class ShulkerListener(private val manager: ShulkerManager) : Listener {

    // ---------------------------------------------------------------- 開く

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onInteract(event: PlayerInteractEvent) {
        val player = event.player

        // 開いている間はワールドへの操作をすべて止める（改造クライアント対策）
        if (manager.sessionOf(player) != null) {
            event.isCancelled = true
            return
        }

        if (event.hand != EquipmentSlot.HAND) return
        if (event.action != Action.RIGHT_CLICK_AIR && event.action != Action.RIGHT_CLICK_BLOCK) return
        if (event.useItemInHand() == Event.Result.DENY) return
        if (player.gameMode != GameMode.ADVENTURE) return
        if (!manager.isShulker(event.item)) return

        // ドアやボタンなどはそのまま使えるようにする（スニーク中ならシュルカーを開く）
        val block = event.clickedBlock
        if (event.action == Action.RIGHT_CLICK_BLOCK && block != null && block.type.isInteractable && !player.isSneaking) return

        event.isCancelled = true
        manager.open(player)
    }

    // ---------------------------------------------------------------- 開いている間のワールド操作を止める
    // 普通のクライアントは画面を開いている間ワールドを操作できないが、改造クライアントはパケットを送れる。
    // 書き戻しは次 tick なので、同じ tick 内に「取り出し → 元アイテムを手放す」をされると複製になる。

    private fun blockWhileOpen(player: Player, event: Cancellable) {
        if (manager.sessionOf(player) != null) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onInteractEntity(event: PlayerInteractEntityEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onInteractAtEntity(event: PlayerInteractAtEntityEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onArmorStand(event: PlayerArmorStandManipulateEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onItemFrame(event: PlayerItemFrameChangeEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onPlace(event: BlockPlaceEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onPickItem(event: PlayerPickItemEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onBucketFill(event: PlayerBucketFillEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onBucketEntity(event: PlayerBucketEntityEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onLeash(event: PlayerLeashEntityEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onShear(event: PlayerShearEntityEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onSwapHands(event: PlayerSwapHandItemsEvent) = blockWhileOpen(event.player, event)

    /** 開いている間はホットバーの持ち替えもさせない */
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onHeldChange(event: PlayerItemHeldEvent) = blockWhileOpen(event.player, event)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onDrop(event: PlayerDropItemEvent) {
        val session = manager.sessionOf(event.player) ?: return
        if (manager.isSessionItem(event.itemDrop.itemStack, session)) event.isCancelled = true
    }

    // ---------------------------------------------------------------- 開いている画面での操作制限

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onClick(event: InventoryClickEvent) {
        val session = event.view.topInventory.getHolder(false) as? ShulkerSession ?: return
        val player = event.whoClicked as? Player ?: return
        if (manager.sessionOf(player) !== session) {
            event.isCancelled = true
            return
        }

        // 元アイテムを手に持っていなければ、何も動かさせずに閉じる
        if (!manager.isHoldingOriginal(player, session)) {
            event.isCancelled = true
            manager.abort(player, session, "元のシュルカーを手に持っていないため操作を止めて閉じます")
            return
        }

        if (shouldBlockClick(event, player, session)) {
            event.isCancelled = true
            return
        }
        manager.scheduleSave(session)
    }

    private fun shouldBlockClick(event: InventoryClickEvent, player: Player, session: ShulkerSession): Boolean {
        val top = event.view.topInventory
        val clicked = event.clickedInventory
        val inv = player.inventory

        // 不明な操作は許可しない
        if (event.action == InventoryAction.UNKNOWN) return true

        // 元のシュルカー自体を動かさせない（クリック・Q・シフト・ダブルクリックなど）
        if (clicked is PlayerInventory && event.slot == session.slot) return true
        if (manager.isSessionItem(event.currentItem, session)) return true
        if (manager.isSessionItem(event.cursor, session)) return true

        // 数字キー: 元のシュルカーが入っているホットバー枠との入れ替え（枠番号でなくアイテムで判定）
        if (event.click == ClickType.NUMBER_KEY && event.hotbarButton in 0..8) {
            val hotbarItem = inv.getItem(event.hotbarButton)
            if (event.hotbarButton == session.slot || manager.isSessionItem(hotbarItem, session)) return true
            if (clicked === top && manager.isShulker(hotbarItem)) return true
        }

        // F（オフハンド入れ替え）: 元アイテムがオフハンドに移る／オフハンドのシュルカーが中に入る
        if (event.click == ClickType.SWAP_OFFHAND) {
            if (manager.isSessionItem(inv.itemInOffHand, session)) return true
            if (clicked === top && manager.isShulker(inv.itemInOffHand)) return true
        }

        // シュルカーの中にシュルカーを入れさせない
        if (clicked === top && manager.isShulker(event.cursor)) return true
        if (clicked !== top && event.isShiftClick && manager.isShulker(event.currentItem)) return true
        if (event.action == InventoryAction.MOVE_TO_OTHER_INVENTORY && clicked !== top && manager.isShulker(event.currentItem)) return true

        return false
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onDrag(event: InventoryDragEvent) {
        val session = event.view.topInventory.getHolder(false) as? ShulkerSession ?: return
        val player = event.whoClicked as? Player ?: return
        if (manager.sessionOf(player) !== session) {
            event.isCancelled = true
            return
        }
        if (!manager.isHoldingOriginal(player, session)) {
            event.isCancelled = true
            manager.abort(player, session, "元のシュルカーを手に持っていないため操作を止めて閉じます")
            return
        }

        val topSize = event.view.topInventory.size
        val touchesTop = event.rawSlots.any { it < topSize }
        val touchesOriginal = event.rawSlots.any { raw ->
            raw >= topSize && (
                manager.isSessionItem(event.view.getItem(raw), session) ||
                    (event.view.getInventory(raw) is PlayerInventory && event.view.convertSlot(raw) == session.slot)
                )
        }
        if (touchesOriginal || (touchesTop && manager.isShulker(event.oldCursor)) || manager.isSessionItem(event.oldCursor, session)) {
            event.isCancelled = true
            return
        }
        manager.scheduleSave(session)
    }

    // ---------------------------------------------------------------- 閉じる・保存

    @EventHandler(priority = EventPriority.MONITOR)
    fun onClose(event: InventoryCloseEvent) {
        val session = event.inventory.getHolder(false) as? ShulkerSession ?: return
        val player = event.player as? Player ?: return
        manager.finish(player, session)
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onQuit(event: PlayerQuitEvent) {
        val player = event.player
        val session = manager.sessionOf(player) ?: return
        manager.finish(player, session, playSound = false)
        player.closeInventory()
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onDeath(event: PlayerDeathEvent) {
        val player = event.player
        val session = manager.sessionOf(player) ?: return
        manager.finishOnDeath(player, session, event.drops, event.keepInventory)
        player.closeInventory()
    }
}
