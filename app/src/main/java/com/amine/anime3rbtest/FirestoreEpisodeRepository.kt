package com.amine.anime3rbtest

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.tasks.await

class FirestoreEpisodeRepository(context: Context) {
    private val appContext = context.applicationContext

    suspend fun saveAnime3rbPage(
        animeId: String,
        episodeId: String,
        page: PageInspection,
        quality: String
    ) {
        require(FirebaseApp.getApps(appContext).isNotEmpty()) {
            "Firebase غير مهيأ بعد. أضف google-services.json أولاً."
        }
        require(animeId.matches(Regex("[A-Za-z0-9_-]{1,100}"))) { "معرّف الأنمي غير صالح." }
        require(episodeId.matches(Regex("[A-Za-z0-9_-]{1,100}"))) { "معرّف الحلقة غير صالح." }

        val auth = FirebaseAuth.getInstance()
        if (auth.currentUser == null) {
            auth.signInAnonymously().await()
        }

        val database = FirebaseFirestore.getInstance()
        val episode = database.collection("anime_list")
            .document(animeId)
            .collection("episodes")
            .document(episodeId)

        episode.set(
            mapOf(
                "animeId" to animeId,
                "episodeId" to episodeId,
                "title" to page.title,
                "description" to page.description,
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            com.google.firebase.firestore.SetOptions.merge()
        ).await()

        episode.collection("servers")
            .document("anime3rb")
            .set(
                mapOf(
                    "name" to "AR",
                    "source" to "anime3rb",
                    "link" to page.finalUrl,
                    "quality" to quality,
                    "iframeUrls" to page.iframeUrls,
                    "updatedAt" to FieldValue.serverTimestamp()
                ),
                com.google.firebase.firestore.SetOptions.merge()
            ).await()
    }
}
