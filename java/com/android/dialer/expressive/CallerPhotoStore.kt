/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License
 */

package com.android.dialer.expressive

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.util.LruCache
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class CallerPhotoState(val image: ImageBitmap? = null, val hasOverride: Boolean = false)

private const val CACHED_PHOTO_MAX_SIZE = 256

private object CallerPhotoCache {
    private val keys = LruCache<String, String>(1024)
    private val photos = object : LruCache<String, CallerPhotoState>(6 * 1024) {
        override fun sizeOf(key: String, value: CallerPhotoState): Int =
            1 + (value.image?.let { it.width * it.height * 4 / 1024 } ?: 0)
    }
    private val contactsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { invalidate() }
    }
    private val preferencesListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> invalidate() }
    private var watching = false
    private var observers = 0
    private var observing = false
    var epoch by mutableIntStateOf(0)
        private set

    fun key(id: String, compute: () -> String): String? =
        (keys.get(id) ?: compute().also { keys.put(id, it) }).ifEmpty { null }

    fun watch(preferences: SharedPreferences) {
        if (watching) return
        watching = true
        preferences.registerOnSharedPreferenceChangeListener(preferencesListener)
    }

    fun invalidate() {
        photos.evictAll()
        epoch++
    }

    fun observeContacts(context: Context) {
        observers++
        if (!observing) observing = try {
            context.contentResolver.registerContentObserver(ContactsContract.AUTHORITY_URI, true, contactsObserver)
            true
        } catch (_: SecurityException) { false }
    }

    fun stopObservingContacts(context: Context) {
        if (--observers > 0) return
        if (observing) context.contentResolver.unregisterContentObserver(contactsObserver)
        observing = false
        photos.evictAll()
    }

    fun get(key: String, maxSize: Int, contactsAllowed: Boolean): CallerPhotoState? =
        if (maxSize > CACHED_PHOTO_MAX_SIZE) null else photos.get("$key|$maxSize|$contactsAllowed")

    fun put(key: String, maxSize: Int, contactsAllowed: Boolean, state: CallerPhotoState) {
        if (maxSize > CACHED_PHOTO_MAX_SIZE || contactsAllowed && !observing) return
        photos.put("$key|$maxSize|$contactsAllowed", state)
    }
}

class CallerPhotoStore(context: Context) {
    private val context = context.applicationContext
    internal val preferences = this.context.getSharedPreferences("caller_photos", Context.MODE_PRIVATE)
    private val directory get() = File(context.filesDir, "caller_photos")

    init { CallerPhotoCache.watch(preferences) }

    internal fun key(number: String): String? {
        val country = (context.getSystemService(TelephonyManager::class.java)?.simCountryIso
            ?.takeIf { it.isNotBlank() } ?: Locale.getDefault().country).uppercase(Locale.ROOT)
        return CallerPhotoCache.key("$country|$number") {
            val network = PhoneNumberUtils.normalizeNumber(PhoneNumberUtils.extractNetworkPortion(number))
            if (network.isBlank()) "" else {
                val canonical = PhoneNumberUtils.formatNumberToE164(network, country) ?: network
                MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            }
        }
    }

    internal fun observeContacts() = CallerPhotoCache.observeContacts(context)
    internal fun stopObservingContacts() = CallerPhotoCache.stopObservingContacts(context)

    suspend fun save(number: String, uri: Uri) = withContext(Dispatchers.IO) {
        val key = requireNotNull(key(number))
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val scale = minOf(1f, 1600f / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                (info.size.height * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        directory.mkdirs()
        val file = File(directory, UUID.randomUUID().toString() + ".jpg")
        val old = preferences.getString(key, null)
        try {
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
            check(preferences.edit().putString(key, file.name).commit())
            old?.let { File(directory, it).delete() }
        } catch (error: Exception) {
            file.delete()
            throw error
        } finally {
            bitmap.recycle()
        }
    }

    suspend fun remove(number: String) = withContext(Dispatchers.IO) {
        key(number)?.let { key ->
            val old = preferences.getString(key, null)
            check(preferences.edit().remove(key).commit())
            old?.let { File(directory, it).delete() }
        }
    }

    internal fun canReadContacts(): Boolean = ContextCompat.checkSelfPermission(context,
        Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    internal suspend fun load(number: String, key: String, maxSize: Int): CallerPhotoState = withContext(Dispatchers.IO) {
        val name = preferences.getString(key, null)
        val custom = name?.let { readPhoto {
            val path = File(directory, name).path
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val options = BitmapFactory.Options().apply { inSampleSize = 1 }
            while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize > maxSize * 2)
                options.inSampleSize *= 2
            BitmapFactory.decodeFile(path, options)?.asImageBitmap()
        } }
        CallerPhotoState(custom ?: loadContactPhoto(number, maxSize), hasOverride = name != null)
    }

    private fun loadContactPhoto(number: String, maxSize: Int): ImageBitmap? = readPhoto {
        if (!canReadContacts()) return@readPhoto null
        val network = PhoneNumberUtils.extractNetworkPortion(number)
        if (network.isBlank()) return@readPhoto null
        val lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(network))
        val columns = if (maxSize <= 256) arrayOf(
            ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI, ContactsContract.PhoneLookup.PHOTO_URI)
        else arrayOf(ContactsContract.PhoneLookup.PHOTO_URI, ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI)
        context.contentResolver.query(lookup, columns, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                for (index in columns.indices) {
                    val uri = cursor.getString(index)?.takeIf { it.isNotBlank() } ?: continue
                    val bitmap = readPhoto {
                        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, Uri.parse(uri))) { decoder, info, _ ->
                            val scale = minOf(1f, maxSize.toFloat() / maxOf(info.size.width, info.size.height))
                            decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                                (info.size.height * scale).toInt().coerceAtLeast(1))
                            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        }.asImageBitmap()
                    }
                    if (bitmap != null) return@readPhoto bitmap
                }
            }
        }
        null
    }

    private inline fun readPhoto(block: () -> ImageBitmap?): ImageBitmap? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        // Missing, unreadable, or corrupt photos fall back to the next source / initials.
        null
    }
}

@Composable
internal fun rememberCallerPhoto(number: String, maxSize: Int = 1600): ImageBitmap? =
    rememberCallerPhotoState(number, maxSize).image

@Composable
internal fun rememberCallerPhotoState(number: String, maxSize: Int = 1600): CallerPhotoState {
    val context = LocalContext.current
    val store = remember(context) { CallerPhotoStore(context) }
    val key = remember(store, number) { store.key(number) }
    var contactsAllowed by remember(store) { mutableStateOf(store.canReadContacts()) }
    val lifecycleOwner = LocalView.current.findViewTreeLifecycleOwner()
    DisposableEffect(store, lifecycleOwner) {
        var attached = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                contactsAllowed = store.canReadContacts()
                if (attached) CallerPhotoCache.invalidate()
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        attached = true
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }
    DisposableEffect(store, key, contactsAllowed) {
        val observing = key != null && contactsAllowed
        if (observing) store.observeContacts()
        onDispose { if (observing) store.stopObservingContacts() }
    }
    val epoch = CallerPhotoCache.epoch
    var photo by remember(store, key, maxSize, contactsAllowed) {
        mutableStateOf(key?.let { CallerPhotoCache.get(it, maxSize, contactsAllowed) } ?: CallerPhotoState())
    }
    LaunchedEffect(store, number, key, epoch, maxSize, contactsAllowed) {
        photo = if (key == null) CallerPhotoState()
            else CallerPhotoCache.get(key, maxSize, contactsAllowed)
                ?: store.load(number, key, maxSize).also { CallerPhotoCache.put(key, maxSize, contactsAllowed, it) }
    }
    return photo
}
