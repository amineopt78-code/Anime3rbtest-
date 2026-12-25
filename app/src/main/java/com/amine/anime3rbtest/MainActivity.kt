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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    var result by remember { mutableStateOf("أدخل رابط صفحة حلقة Anime3rb ثم اضغط تحليل الصفحة.") }
    var isLoading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val qualities = listOf("1080p", "720p", "480p", "360p", "240p")

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.Top
            ) {
                Text("Anime3rb Test", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(8.dp))
                Text("اختبار قراءة صفحة الحلقة ومعلومات التضمين العامة.")
                Spacer(Modifier.height(20.dp))
                OutlinedTextField(
                    value = episodeUrl,
                    onValueChange = { episodeUrl = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("رابط صفحة الحلقة") },
                    placeholder = { Text("https://anime3rb.com/episode/...") },
                    singleLine = true
                )
                Spacer(Modifier.height(16.dp))
                Text("الجودة المطلوبة", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    qualities.take(3).forEach { quality ->
                        FilterChip(selectedQuality == quality, { selectedQuality = quality }, label = { Text(quality) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    qualities.drop(3).forEach { quality ->
                        FilterChip(selectedQuality == quality, { selectedQuality = quality }, label = { Text(quality) })
                    }
                }
                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = {
                        if (!isLoading) {
                            isLoading = true
                            result = "جارٍ تحميل صفحة الحلقة..."
                            scope.launch {
                                result = try {
                                    val page = withContext(Dispatchers.IO) {
                                        Anime3rbPageInspector.inspect(episodeUrl)
                                    }
                                    buildString {
                                        appendLine(page.message)
                                        appendLine()
                                        appendLine("العنوان: ${page.title}")
                                        if (page.description.isNotBlank()) appendLine("الوصف: ${page.description}")
                                        appendLine("الجودة المختارة: $selectedQuality")
                                        appendLine("الرابط النهائي للصفحة: ${page.finalUrl}")
                                        appendLine()
                                        appendLine("روابط الإطارات:")
                                        if (page.iframeUrls.isEmpty()) appendLine("لا توجد روابط iframe ظاهرة.")
                                        else page.iframeUrls.forEachIndexed { index, url ->
                                            appendLine("${index + 1}. $url")
                                        }
                                        appendLine()
                                        append("هذه مرحلة فحص HTML فقط؛ لا نتجاوز تسجيل الدخول أو CAPTCHA أو DRM ولا نستخرج روابط محمية.")
                                    }
                                } catch (error: Exception) {
                                    "فشل التحليل: ${error.message ?: "خطأ غير معروف"}"
                                } finally {
                                    isLoading = false
                                }
                            }
                        }
                    },
                    enabled = !isLoading && episodeUrl.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isLoading) CircularProgressIndicator()
                    else Text("تحليل صفحة الحلقة")
                }
                Spacer(Modifier.height(16.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(result, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    "المرحلة الحالية: قراءة عنوان الصفحة والوصف وروابط iframe المعلنة علنًا. ربط AW Player يأتي بعد التأكد من شكل البيانات.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
