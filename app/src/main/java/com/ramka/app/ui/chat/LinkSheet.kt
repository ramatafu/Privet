package com.ramka.app.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Метка аннотации ссылки в [AnnotatedString]. */
internal const val URL_TAG = "URL"

/**
 * Текст сообщения со ссылками: ссылки подчёркнуты и помечены аннотацией [URL_TAG], остальной текст не меняется. Ссылки сами ничего не
 * открывают: тап лишь вызывает меню [LinkActionsSheet] (приватность — никаких переходов без явного действия).
 */
internal fun linkifiedText(text: String): AnnotatedString {
    val links = LinkParser.find(text)
    return buildAnnotatedString {
        append(text)
        for (link in links) {
            addStyle(SpanStyle(textDecoration = TextDecoration.Underline), link.start, link.end)
            addStringAnnotation(URL_TAG, link.url, link.start, link.end)
        }
    }
}

/** Меню ссылки: «Открыть» и «Копировать». Показывается по тапу на ссылку; без выбора ничего не происходит. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LinkActionsSheet(url: String, onOpen: () -> Unit, onCopy: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            Text(
                text = url,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            LinkActionRow(Icons.Filled.OpenInNew, "Открыть", onOpen)
            LinkActionRow(Icons.Filled.ContentCopy, "Копировать", onCopy)
        }
    }
}

@Composable
private fun LinkActionRow(icon: ImageVector, title: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.width(16.dp))
        Text(title, style = MaterialTheme.typography.bodyLarge)
    }
}
