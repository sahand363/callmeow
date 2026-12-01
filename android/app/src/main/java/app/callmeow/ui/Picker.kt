package app.callmeow.ui

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.callmeow.R
import app.callmeow.net.Prefs

/** The neko stickers bundled in assets/stickers (neko_01.webp …). */
object Stickers {
    private var names: List<String>? = null
    private val cache = HashMap<String, ImageBitmap>()
    private val oldCat = Regex("^cat_(\\d{1,3})$")

    fun all(c: Context): List<String> = names ?: (c.assets.list("stickers") ?: emptyArray())
        .filter { it.endsWith(".webp") }.map { it.removeSuffix(".webp") }.sorted().also { names = it }

    /**
     * 0.3 sent cat_01 … cat_37, which are no longer bundled: old messages (and stickers from
     * friends still on 0.3) show a neko sticker instead, cat_NN -> neko_((NN-1) % 30 + 1).
     */
    fun resolve(id: String): String {
        val n = oldCat.find(id)?.groupValues?.get(1)?.toIntOrNull() ?: return id
        return "neko_%02d".format(java.util.Locale.ROOT, (n - 1).mod(30) + 1)
    }

    fun bitmap(c: Context, id: String): ImageBitmap? = synchronized(cache) {
        val real = resolve(id)
        cache[real] ?: runCatching {
            c.assets.open("stickers/$real.webp").use { BitmapFactory.decodeStream(it) }.asImageBitmap()
        }.getOrNull()?.also { cache[real] = it }
    }
}

@Composable
fun StickerImage(id: String, size: Dp, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val bmp = remember(id) { Stickers.bitmap(ctx, id) }
    if (bmp != null) Image(bmp, contentDescription = null, modifier = modifier.size(size))
    else Box(modifier.size(size), contentAlignment = Alignment.Center) { Text("\uD83D\uDC31", fontSize = 48.sp) }
}

private val EMOJI = (
    "😀 😃 😄 😁 😆 😅 😂 🤣 😊 😇 🙂 🙃 😉 😌 😍 🥰 😘 😗 😙 😚 😋 😛 😝 😜 🤪 🤨 🧐 🤓 😎 🥳 " +
        "😏 😒 😞 😔 😟 😕 🙁 😣 😖 😫 😩 🥺 😢 😭 😤 😠 😡 🤬 🤯 😳 🥵 🥶 😱 😨 😰 😥 😓 🤗 🤔 🤭 " +
        "🤫 🤥 😶 😐 😑 😬 🙄 😯 😦 😧 😮 😲 🥱 😴 🤤 😪 😵 🤐 🥴 🤢 🤮 🤧 😷 🤒 🤕 🤑 🤠 😈 👻 💀 " +
        "😺 😸 😹 😻 😼 😽 🙀 😿 😾 🐱 🐈 🐾 🐶 🐭 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐸 🐵 🐔 🐧 🐦 🦄 🐝 " +
        "👍 👎 👌 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ ✋ 🤚 🖐️ 👋 🤝 🙏 👏 🙌 💪 ✍️ 💅 👀 👄 💋 🫶 🤌 🤲 " +
        "❤️ 🧡 💛 💚 💙 💜 🖤 🤍 🤎 💔 ❣️ 💕 💞 💓 💗 💖 💘 💝 ✨ ⭐ 🌟 🔥 💯 💥 💫 💦 💨 🎉 🎊 🎁 " +
        "🌹 🌸 🌼 🌻 🌷 🍀 🌈 ☀️ 🌙 ⛅ ☔ ❄️ ☕ 🍵 🍰 🎂 🍕 🍔 🍟 🍿 🍩 🍪 🍫 🍦 🍉 🍓 🍒 🍎 🍌 🐟 " +
        "⚽ 🏀 🎮 🎧 🎵 🎶 📱 💻 📷 🎬 📚 ✏️ 💡 ⏰ 🏠 🚗 ✈️ 🚀 🌍 💰 ✅ ❌ ❓ ❗ 💤 🆗 🆒 🔔 🔕 🇮🇷"
    ).split(" ").filter { it.isNotBlank() }

/** Emoji and neko stickers, shown in place of the keyboard. */
@Composable
fun EmojiStickerPanel(onEmoji: (String) -> Unit, onSticker: (String) -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    var recentEmoji by remember { mutableStateOf(Prefs.recentEmoji.split(" ").filter { it.isNotBlank() }) }
    var recentStickers by remember {
        // recents from 0.3 may hold cat_NN ids: show (and send) their neko replacement
        mutableStateOf(Prefs.recentStickers.split(" ").filter { it.isNotBlank() }.map { Stickers.resolve(it) }.distinct())
    }
    Column(modifier.fillMaxWidth().height(300.dp).background(MaterialTheme.colorScheme.surfaceContainer)) {
        TabRow(selectedTabIndex = tab, containerColor = MaterialTheme.colorScheme.surfaceContainer) {
            Tab(tab == 0, { tab = 0 }, text = { Text(stringResource(R.string.emoji)) })
            Tab(tab == 1, { tab = 1 }, text = { Text(stringResource(R.string.stickers)) })
        }
        if (tab == 0) {
            LazyVerticalGrid(GridCells.Adaptive(44.dp), Modifier.padding(horizontal = 6.dp)) {
                if (recentEmoji.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) { Header(stringResource(R.string.recent)) }
                    items(recentEmoji, key = { "r$it" }) { e -> EmojiCell(e) { pickEmoji(e, onEmoji) { recentEmoji = it } } }
                    item(span = { GridItemSpan(maxLineSpan) }) { Header(stringResource(R.string.emoji)) }
                }
                items(EMOJI, key = { it }) { e -> EmojiCell(e) { pickEmoji(e, onEmoji) { recentEmoji = it } } }
            }
        } else {
            val all = remember { Stickers.all(ctx) }
            LazyVerticalGrid(GridCells.Adaptive(84.dp), Modifier.padding(horizontal = 6.dp)) {
                if (recentStickers.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) { Header(stringResource(R.string.recent)) }
                    items(recentStickers, key = { "r$it" }) { s -> StickerCell(s) { pickSticker(s, onSticker) { recentStickers = it } } }
                    item(span = { GridItemSpan(maxLineSpan) }) { Header(stringResource(R.string.stickers)) }
                }
                items(all, key = { it }) { s -> StickerCell(s) { pickSticker(s, onSticker) { recentStickers = it } } }
            }
        }
    }
}

private fun pickEmoji(e: String, send: (String) -> Unit, update: (List<String>) -> Unit) {
    val l = (listOf(e) + Prefs.recentEmoji.split(" ").filter { it.isNotBlank() && it != e }).take(16)
    Prefs.recentEmoji = l.joinToString(" ")
    update(l)
    send(e)
}

private fun pickSticker(s: String, send: (String) -> Unit, update: (List<String>) -> Unit) {
    val l = (listOf(s) + Prefs.recentStickers.split(" ").filter { it.isNotBlank() }.map { Stickers.resolve(it) }.filter { it != s })
        .distinct().take(8)
    Prefs.recentStickers = l.joinToString(" ")
    update(l)
    send(s)
}

@Composable
private fun Header(t: String) {
    Text(t, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(6.dp))
}

@Composable
private fun EmojiCell(e: String, onClick: () -> Unit) {
    Box(
        Modifier.aspectRatio(1f).clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(e, fontSize = 26.sp) }
}

@Composable
private fun StickerCell(s: String, onClick: () -> Unit) {
    Box(
        Modifier.aspectRatio(1f).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(4.dp),
        contentAlignment = Alignment.Center,
    ) { StickerImage(s, 76.dp) }
}
