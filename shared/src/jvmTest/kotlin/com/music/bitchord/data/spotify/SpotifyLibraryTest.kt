package com.music.bitchord.data.spotify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class SpotifyLibraryTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun playlistsUseTheOfficialWebApiShape() {
        val root = json.parseToJsonElement(
            """
            {"items":[
              {"id":"abc","name":"Road","owner":{"display_name":"Amit"},
               "images":[{"url":"https://i.scdn.co/x","width":640,"height":640}]}
            ],"total":1}
            """.trimIndent(),
        ).jsonObject
        val items = parseWebPlaylistsPage(root)
        assertEquals("abc", items.single().id)
        assertEquals("Road", items.single().name)
        assertEquals("Amit", items.single().owner)
        assertEquals("https://i.scdn.co/x", items.single().imageUrl)
    }

    @Test
    fun tracksReadTitleArtistAndDuration() {
        val root = json.parseToJsonElement(
            """
            {"items":[
              {"track":{"id":"t1","name":"Song","artists":[{"name":"Artist"}],
                "album":{"name":"Album","images":[{"url":"https://img","width":640,"height":640}]},
                "duration_ms":180000}}
            ],"total":1}
            """.trimIndent(),
        ).jsonObject
        val track = parseWebPlaylistTracksPage(root).single()
        assertEquals("t1", track.id)
        assertEquals("Song", track.title)
        assertEquals("Artist", track.artist)
        assertEquals("Album", track.album)
        assertEquals(180000, track.durationMs)
        assertEquals("https://img", track.imageUrl)
    }


}
