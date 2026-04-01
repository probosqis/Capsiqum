/*
 * Copyright 2023-2026 wcaokaze
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.wcaokaze.probosqis.capsiqum.page

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.wcaokaze.probosqis.panoptiqon.WritableCache
import com.wcaokaze.probosqis.panoptiqon.compose.asState
import com.wcaokaze.probosqis.panoptiqon.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jetbrains.annotations.VisibleForTesting
import kotlin.time.Duration.Companion.seconds

@Serializable
abstract class Page

fun PageId(clock: Clock = Clock.System) = PageId(
   clock.now().toEpochMilliseconds()
)

/**
 * その名の通り[Page]のIDだが、[PageStack]に挿入されるときに[SavedPageState]が
 * 生成されるのと同時にIDが発行されるため、[Page]自身はIDを知らない
 */
@Serializable
@JvmInline
value class PageId(val value: Long)

internal expect class JsonElementSaver<T>(saver: Saver<T, *>) : Saver<T, String>

internal expect object PageStateHiddenArguments {
   fun get(): PageState.Arguments
   fun set(args: PageState.Arguments)
}

@Stable
abstract class PageState<out P : Page> {
   val page: P
   val pageId: PageId
   val pageStateScope: CoroutineScope
   val stateSaver: StateSaver

   init {
      val args = PageStateHiddenArguments.get()
      pageStateScope = args.coroutineScope
      @Suppress("UNCHECKED_CAST")
      page = args.page as P
      pageId = args.pageId
      stateSaver = args.stateSaver
   }

   protected inline fun <T> save(
      key: String,
      serializer: KSerializer<T>,
      crossinline init: () -> T,
      crossinline recover: () -> T
   ): MutableState<T> = stateSaver.save(key, serializer, init, recover)

   protected fun <T> save(
      key: String,
      serializer: KSerializer<T>,
      init: () -> T
   ): MutableState<T> = stateSaver.save(key, serializer, init)

   protected inline fun <T> save(
      key: String,
      saver: Saver<T, *>,
      crossinline init: () -> T,
      crossinline recover: () -> T
   ): MutableState<T> = stateSaver.save(key, saver, init, recover)

   protected fun <T> save(
      key: String,
      saver: Saver<T, *>,
      init: () -> T
   ): MutableState<T> = stateSaver.save(key, saver, init)

   internal class Arguments(
      val page: Page,
      val pageId: PageId,
      val coroutineScope: CoroutineScope,
      val stateSaver: StateSaver,
   )

   @Stable
   class StateSaver(
      private val cache: WritableCache<JsonObject>,
      @PublishedApi
      internal val wasCacheDeleted: Boolean,
      private val pageStateScope: CoroutineScope
   ) {
      interface CacheRepository {
         fun save(
            pageId: PageId,
            serializedPageState: String
         ): WritableCache<String>

         fun load(pageId: PageId): WritableCache<String>
      }

      /**
       * @param init Pageが起動されるときの初期値
       * @param recover
       *   容量不足等の理由により保存されたデータが削除されたあと再初期化する際の値
       */
      inline fun <T> save(
         key: String,
         serializer: KSerializer<T>,
         crossinline init: () -> T,
         crossinline recover: () -> T
      ): MutableState<T> {
         return save(key, serializer) {
            if (wasCacheDeleted) { recover() } else { init() }
         }
      }

      fun <T> save(
         key: String,
         serializer: KSerializer<T>,
         init: () -> T
      ): MutableState<T> {
         return ElementState(key, serializer, init)
      }

      inline fun <T> save(
         key: String,
         saver: Saver<T, *>,
         crossinline init: () -> T,
         crossinline recover: () -> T
      ): MutableState<T> {
         return save(key, saver) {
            if (wasCacheDeleted) { recover() } else { init() }
         }
      }

      fun <T> save(
         key: String,
         saver: Saver<T, *>,
         init: () -> T
      ): MutableState<T> {
         return AutoSaveableElementState(key, saver, init, pageStateScope)
      }

      @VisibleForTesting
      internal val serializedStateProperties = mutableStateMapOf<String, String>()

      init {
         pageStateScope.launch {
            snapshotFlow { cache.asState().value }
               .collectLatest {
                  val newState = it.toMutableMap()

                  val iter = serializedStateProperties.iterator()
                  while (iter.hasNext()) {
                     val entry = iter.next()
                     val newValue = newState.remove(entry.key)
                     when {
                        newValue == null -> {
                           iter.remove()
                        }

                        newValue is JsonPrimitive
                            && newValue.isString
                            && newValue.content != entry.value ->
                        {
                           entry.setValue(newValue.content)
                        }
                     }
                  }

                  for ((key, value) in newState) {
                     if (value is JsonPrimitive && value.isString) {
                        serializedStateProperties[key] = value.content
                     }
                  }
               }
         }
      }

      private abstract inner class PropertySaver<T>(
         private val propertyKey: String
      ) : MutableState<T> {
         protected var serializedValue: String?
            get() = serializedStateProperties[propertyKey]
            set(value) {
               if (value == null) {
                  serializedStateProperties.remove(propertyKey)
                  cache.update { current ->
                     val removed = buildMap {
                        putAll(current)
                        remove(propertyKey)
                     }
                     JsonObject(removed)
                  }
               } else {
                  serializedStateProperties[propertyKey] = value
                  cache.update { current ->
                     JsonObject(current + (propertyKey to JsonPrimitive(value)))
                  }
               }
            }
      }

      private inner class ElementState<T>(
         key: String,
         private val serializer: KSerializer<T>,
         private val init: () -> T
      ) : PropertySaver<T>(key) {
         init {
            if (serializedValue == null) {
               initialize()
            }
         }

         override var value: T
            get() {
               val json = serializedValue
               return if (json != null) {
                  try {
                     Json.decodeFromString(serializer, json)
                  } catch (_: Exception) {
                     initialize()
                  }
               } else {
                  initialize()
               }
            }
            set(value) {
               updateSource(value)
            }

         override fun component1(): T = value
         override fun component2(): (T) -> Unit = { value = it }

         private fun updateSource(value: T) {
            serializedValue = Json.encodeToString(serializer, value)
         }

         private fun initialize(): T {
            val initValue = init()
            updateSource(initValue)
            return initValue
         }
      }

      private inner class AutoSaveableElementState<T>(
         key: String,
         saver: Saver<T, *>,
         private val init: () -> T,
         pageStateCoroutineScope: CoroutineScope
      ) : PropertySaver<T>(key) {
         private val jsonSaver = JsonElementSaver(saver)

         private val mutex = Mutex()
         private var savedJson: String? = serializedValue

         override var value: T by mutableStateOf(
            restoreOrInstantiate(serializedValue)
         )

         init {
            pageStateCoroutineScope.launch {
               launch {
                  @OptIn(FlowPreview::class)
                  snapshotFlow { save(value) }
                     .debounce(2.seconds)
                     .collectLatest(::updateSource)
               }

               launch {
                  snapshotFlow { serializedStateProperties[key] }
                     .drop(1)
                     .map { (it as? JsonPrimitive)?.contentOrNull }
                     .collectLatest(::onSourceChanged)
               }
            }
         }

         override fun component1(): T = value
         override fun component2(): (T) -> Unit = { value = it }

         private fun save(value: T): String? {
            return with (jsonSaver) {
               val scope = SaverScope { true }
               scope.save(value)
            }
         }

         private fun restoreOrInstantiate(savedJson: String?): T {
            return savedJson?.let { jsonSaver.restore(it) } ?: init()
         }

         private suspend fun updateSource(value: String?) {
            mutex.withLock {
               savedJson = value

               if (serializedValue == value) { return }
               serializedValue = value
            }
         }

         private suspend fun onSourceChanged(newSavedJson: String?) {
            val oldValue = value
            val newValue = mutex.withLock {
               if (serializedValue != newSavedJson) { return }

               val prevSavedElement = savedJson
               if (newSavedJson == prevSavedElement) { return }

               savedJson = newSavedJson
               val restoredValue = restoreOrInstantiate(newSavedJson)
               value = restoredValue
               restoredValue
            }

            // JsonElementが変化したのに復元後のインスタンスが同一になる場合がある
            // （JsonElementがnullでinit()呼び出しが行われた場合等）
            // その場合snapshotFlowは再実行されずvalueがsourceに反映されないため
            // ここで明示的に行う
            if (newValue == oldValue) {
               val savedElement = save(newValue)
               updateSource(savedElement)
            }
         }

         private fun isChanged(
            oldElement: JsonElement?,
            newElement: JsonElement?
         ): Boolean {
            return when (newElement) {
               null -> oldElement != null
               is JsonNull -> oldElement !is JsonNull
               is JsonPrimitive -> {
                  if (oldElement !is JsonPrimitive) { return true }
                  if (newElement.isString != oldElement.isString) { return true }
                  if (newElement.content != oldElement.content) { return true }
                  false
               }
               is JsonArray -> {
                  if (oldElement !is JsonArray) { return true }
                  if (newElement.size != oldElement.size) { return true }
                  for (i in newElement.indices) {
                     if (isChanged(newElement[i], oldElement[i])) { return true }
                  }
                  false
               }
               is JsonObject -> {
                  if (oldElement !is JsonObject) { return true }
                  if (newElement.size != oldElement.size) { return true }
                  for ((newKey, newValue) in newElement.entries) {
                     val oldValue = oldElement[newKey]
                     if (isChanged(newValue, oldValue)) { return true }
                  }
                  false
               }
            }
         }
      }
   }
}
