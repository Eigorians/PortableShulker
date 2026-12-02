package com.eastcompany.eastsub.portableShulker

import io.papermc.paper.datacomponent.DataComponentTypes
import io.papermc.paper.datacomponent.item.ItemContainerContents
import net.kyori.adventure.text.Component
import org.bukkit.NamespacedKey
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.Tag
import org.bukkit.block.Lockable
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.persistence.PersistentDataType
import java.util.UUID

/**
 * 開いているシュルカーの管理と、元アイテムへの書き戻しを担当する。
 *
 * 複製対策の考え方:
 * - 元アイテムには開いている間だけ PDC に一時 UUID を付け、書き戻し先はその UUID で特定する。
 *   一致するアイテムが見つからなければ保存しない（中身は失われるが、複製は起きない）。
 * - 仮想インベントリは変更のたびに次 tick で書き戻すので、異常終了しても失うのは最大 1 tick 分。
 */
class ShulkerManager(private val plugin: PortableShulker) {

    private val sessionKey = NamespacedKey(plugin, "session")
    private val sessions = HashMap<UUID, ShulkerSession>()

    fun sessionOf(player: Player): ShulkerSession? = sessions[player.uniqueId]

    fun isShulker(item: ItemStack?): Boolean =
        item != null && !item.isEmpty && Tag.SHULKER_BOXES.isTagged(item.type)

    /** このセッションの一時 UUID が付いたアイテムか */
    fun isSessionItem(item: ItemStack?, session: ShulkerSession): Boolean {
        if (item == null || item.isEmpty) return false
        val id = item.persistentDataContainer.get(sessionKey, PersistentDataType.STRING) ?: return false
        return id == session.sessionId.toString()
    }

    /** 鍵（lock）付きのシュルカーか。鍵付きは手持ちでは開けない */
    fun isLocked(item: ItemStack): Boolean {
        if (item.dataTypes.any { it.key().asString() == "minecraft:lock" }) return true
        val state = (item.itemMeta as? BlockStateMeta)?.blockState as? Lockable ?: return false
        return state.isLocked
    }

    /** 開いたときと同じホットバー枠を選んでいて、そこに元アイテムがあるか */
    fun isHoldingOriginal(player: Player, session: ShulkerSession): Boolean {
        val inv = player.inventory
        return inv.heldItemSlot == session.slot && isSessionItem(inv.getItem(session.slot), session)
    }

    /** 元アイテムが見当たらないなど異常時: これ以上操作させずに閉じる */
    fun abort(player: Player, session: ShulkerSession, reason: String) {
        if (sessions[session.playerId] !== session) return
        plugin.logger.warning("${player.name}: $reason")
        finish(player, session, playSound = false)
        // クリックイベントの処理中に閉じると不安定なので次 tick で閉じる
        plugin.server.scheduler.runTask(plugin, Runnable {
            if (player.openInventory.topInventory.getHolder(false) === session) player.closeInventory()
        })
    }

    // ---------------------------------------------------------------- open

    fun open(player: Player): Boolean {
        if (sessions.containsKey(player.uniqueId)) return false
        val inv = player.inventory
        val slot = inv.heldItemSlot
        val original = inv.getItem(slot)
        if (!isShulker(original) || original!!.amount != 1) return false
        if (isLocked(original)) return false

        val sessionId = UUID.randomUUID()
        val title = original.getData(DataComponentTypes.CUSTOM_NAME)
            ?: Component.translatable("container.shulkerBox")
        val session = ShulkerSession(player.uniqueId, sessionId, slot, title)

        // 中身を仮想インベントリへ
        val contents = original.getData(DataComponentTypes.CONTAINER)?.contents().orEmpty()
        val array = arrayOfNulls<ItemStack>(ShulkerSession.SIZE)
        contents.forEachIndexed { i, item ->
            if (i < array.size && !item.isEmpty) array[i] = item.clone()
        }
        session.inventory.contents = array

        // 元アイテムに一時 UUID を付ける（古いタグが残っていても上書きする）
        val tagged = original.clone()
        tagged.editPersistentDataContainer { it.set(sessionKey, PersistentDataType.STRING, sessionId.toString()) }
        inv.setItem(slot, tagged)

        sessions[player.uniqueId] = session
        if (player.openInventory(session.inventory) == null) {
            // 他プラグインにキャンセルされた等。タグを外して元に戻す
            sessions.remove(player.uniqueId)
            untag(player, session)
            return false
        }
        player.playSound(player.location, Sound.BLOCK_SHULKER_BOX_OPEN, SoundCategory.BLOCKS, 0.5f, 1.0f)
        return true
    }

    // ---------------------------------------------------------------- save

    /** 変更後に次 tick で書き戻す予約をする */
    fun scheduleSave(session: ShulkerSession) {
        if (session.saveScheduled) return
        session.saveScheduled = true
        plugin.server.scheduler.runTask(plugin, Runnable {
            session.saveScheduled = false
            if (sessions[session.playerId] !== session) return@Runnable
            val player = plugin.server.getPlayer(session.playerId) ?: return@Runnable
            if (!writeBack(player, session, finish = false)) {
                abort(player, session, "開いているシュルカーの元アイテムが見つからないため閉じます")
            }
        })
    }

    /**
     * 閉じる。中身を書き戻してタグを外し、セッションを消す。何度呼んでも安全。
     * 実際の GUI を閉じるのは呼び出し側（InventoryCloseEvent 中は不要）。
     */
    fun finish(player: Player, session: ShulkerSession, playSound: Boolean = true) {
        if (sessions[session.playerId] !== session) return
        sessions.remove(session.playerId)
        ejectNestedShulkers(player, session)
        if (!writeBack(player, session, finish = true)) {
            plugin.logger.warning("${player.name}: シュルカーの元アイテムが見つからないため中身を保存しませんでした")
        }
        session.inventory.clear()
        if (playSound) {
            player.playSound(player.location, Sound.BLOCK_SHULKER_BOX_CLOSE, SoundCategory.BLOCKS, 0.5f, 1.0f)
        }
    }

    /**
     * 死亡時用。ドロップ／保持リストとインベントリの中から一時 UUID 付きのアイテムを探して書き戻す。
     */
    fun finishOnDeath(player: Player, session: ShulkerSession, drops: MutableList<ItemStack>, keepInventory: Boolean) {
        if (sessions[session.playerId] !== session) return
        sessions.remove(session.playerId)

        // 入っていてはいけないシュルカーと、カーソル上のアイテムはドロップへ回す
        val nested = takeNestedShulkers(session)
        if (keepInventory) {
            nested.forEach { giveOrDrop(player, it) }
        } else {
            drops += nested
            val cursor = player.itemOnCursor
            if (!cursor.isEmpty) {
                drops += cursor.clone()
                player.setItemOnCursor(null)
            }
        }

        val contents = contentsOf(session)
        var saved = false
        for (i in drops.indices) {
            if (isSessionItem(drops[i], session)) {
                drops[i] = applyContents(drops[i], contents, removeTag = true)
                saved = true
            }
        }
        if (writeBack(player, session, finish = true)) saved = true
        if (!saved) {
            plugin.logger.warning("${player.name}: 死亡時にシュルカーの元アイテムが見つからず中身を保存しませんでした")
        }
        session.inventory.clear()
    }

    /** 全員分を保存して閉じる（onDisable 用） */
    fun finishAll() {
        for (session in sessions.values.toList()) {
            val player = plugin.server.getPlayer(session.playerId)
            if (player == null) {
                sessions.remove(session.playerId)
                continue
            }
            finish(player, session, playSound = false)
            player.closeInventory()
        }
    }

    // ---------------------------------------------------------------- internals

    private fun contentsOf(session: ShulkerSession): List<ItemStack> =
        session.inventory.contents.map { it?.clone() ?: ItemStack.empty() }

    private fun applyContents(item: ItemStack, contents: List<ItemStack>, removeTag: Boolean): ItemStack {
        val copy = item.clone()
        copy.setData(DataComponentTypes.CONTAINER, ItemContainerContents.containerContents(contents))
        if (removeTag) copy.editPersistentDataContainer { it.remove(sessionKey) }
        return copy
    }

    /**
     * 元アイテムを探して中身を書き戻す。まず開いたスロット、なければインベントリ全体を UUID で探す。
     * @return 書き戻せたら true
     */
    private fun writeBack(player: Player, session: ShulkerSession, finish: Boolean): Boolean {
        val inv = player.inventory
        val slot = findSlot(player, session) ?: return false
        val item = inv.getItem(slot) ?: return false
        inv.setItem(slot, applyContents(item, contentsOf(session), removeTag = finish))
        return true
    }

    private fun findSlot(player: Player, session: ShulkerSession): Int? {
        val inv = player.inventory
        if (isSessionItem(inv.getItem(session.slot), session)) return session.slot
        for (i in 0 until inv.size) {
            if (isSessionItem(inv.getItem(i), session)) return i
        }
        return null
    }

    private fun untag(player: Player, session: ShulkerSession) {
        val inv = player.inventory
        val slot = findSlot(player, session) ?: return
        val item = inv.getItem(slot)?.clone() ?: return
        item.editPersistentDataContainer { it.remove(sessionKey) }
        inv.setItem(slot, item)
    }

    /** 念のため: 何らかの経路で中にシュルカーが入っていたら取り出す */
    private fun takeNestedShulkers(session: ShulkerSession): List<ItemStack> {
        val out = ArrayList<ItemStack>()
        val inv = session.inventory
        for (i in 0 until inv.size) {
            val item = inv.getItem(i)
            if (isShulker(item)) {
                out += item!!.clone()
                inv.setItem(i, null)
            }
        }
        return out
    }

    private fun ejectNestedShulkers(player: Player, session: ShulkerSession) {
        takeNestedShulkers(session).forEach { giveOrDrop(player, it) }
    }

    private fun giveOrDrop(player: Player, item: ItemStack) {
        player.inventory.addItem(item).values.forEach { player.world.dropItemNaturally(player.location, it) }
    }
}
