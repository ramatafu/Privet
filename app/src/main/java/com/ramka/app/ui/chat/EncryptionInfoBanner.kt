package com.ramka.app.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Ключ элемента в LazyColumn: не пересекается с localId сообщений. */
internal const val ENCRYPTION_BANNER_KEY = "privet:encryption-info"

private const val ENCRYPTION_INFO_TEXT =
    "Сквозное шифрование XChaCha20-Poly1305. Ключи хранятся в Android Keystore + SecureKeyStore, только на ваших устройствах. " +
        "Off-grid (LAN/LoRa), без серверов. Forward secrecy: по LAN — свежие ключи на каждое соединение; " +
        "по LoRa — эпохи и хэш-храповик (в протоколе заложены, включение — в разработке)."

/**
 * Системная подсказка о шифровании в начале чата. [extraLine] — добавочная строка (в группе: число участников); у личного чата `null`.
 * Не сообщение: без пузыря, времени, статуса и записи в БД.
 * Текст по центру, приглушённого цвета, отступы сверху и снизу 16dp.
 */
@Composable
fun EncryptionInfoBanner(modifier: Modifier = Modifier, extraLine: String? = null) {
    val color = MaterialTheme.colorScheme.secondary
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Filled.Lock,
            contentDescription = null, // декоративный: смысл несёт текст
            tint = color,
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(6.dp))
        if (extraLine == null) {
            // Личный чат: разметка без изменений.
            Text(
                text = ENCRYPTION_INFO_TEXT,
                style = MaterialTheme.typography.labelMedium,
                color = color,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f, fill = false)
            )
        } else {
            // Группа: тот же текст и одна добавочная строка («Группа: N участников.»).
            Column(modifier = Modifier.weight(1f, fill = false), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(text = ENCRYPTION_INFO_TEXT, style = MaterialTheme.typography.labelMedium, color = color, textAlign = TextAlign.Center)
                Spacer(Modifier.height(4.dp))
                Text(text = extraLine, style = MaterialTheme.typography.labelMedium, color = color, textAlign = TextAlign.Center)
            }
        }
    }
}
