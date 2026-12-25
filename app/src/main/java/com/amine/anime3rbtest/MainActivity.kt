package com.amine.anime3rbtest

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.net.URI

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { Anime3rbTestApp() }
    }
}

@Composable
private fun Anime3rbTestApp() {
    var episodeUrl by remember { mutableStateOf("") }
    var selectedQuality by remember { mutableStateOf("720p") }
    var result by remember { mutableStateOf("أدخل رابط صفحة حلقة لاختبار تنسيقه.") }

    val qualities = listOf("1080p", "720p", "480p", "360p", "240p")

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.Top
            ) {
                Text("Anime3rb Test", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(8.dp))
                Text("بيئة مستقلة لاختبار روابط الحلقات والجودات.")
                Spacer(Modifier.height(20.dp))

                OutlinedTextField(
                    value = episodeUrl,
                    onValueChange = { episodeUrl = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("رابط صفحة الحلقة") },
                    placeholder = { Text("https://...") },
                    singleLine = false
                )

                Spacer(Modifier.height(16.dp))
                Text("الجودة", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    qualities.take(3).forEach { quality ->
                        FilterChip(
                            selected = selectedQuality == quality,
                            onClick = { selectedQuality = quality },
                            label = { Text(quality) }
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    qualities.drop(3).forEach { quality ->
                        FilterChip(
                            selected = selectedQuality == quality,
                            onClick = { selectedQuality = quality },
                            label = { Text(quality) }
                        )
                    }
                }

                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = {
                        result = validateEpisodeUrl(episodeUrl, selectedQuality)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("اختبار الرابط")
                }

                Spacer(Modifier.height(16.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = result,
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }

                Spacer(Modifier.height(16.dp))
                Text(
                    "ملاحظة: هذه النسخة تتحقق من بنية الرابط فقط؛ لم نضف محلّل الفيديو بعد.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

private fun validateEpisodeUrl(rawUrl: String, quality: String): String {
    return try {
        val uri = URI(rawUrl.trim())
        val host = uri.host?.lowercase().orEmpty()
        val validHost = host == "anime3rb.com" || host.endsWith(".anime3rb.com")
        val validPath = Regex("^/episode/[^/]+/[^/]+/?$").matches(uri.path.orEmpty())
        val validScheme = uri.scheme.equals("https", ignoreCase = true)

        if (validScheme && validHost && validPath) {
            "الرابط صالح مبدئياً.\nالجودة المختارة: $quality\n\nلم يتم استخراج رابط الفيديو النهائي في هذه المرحلة."
        } else {
            "الرابط لا يطابق الصيغة المتوقعة لصفحة الحلقة. تحقق من الرابط."
        }
    } catch (_: Exception) {
        "تعذّر قراءة الرابط. تأكد أنه رابط HTTPS كامل."
    }
}
