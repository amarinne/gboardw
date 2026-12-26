package com.ez.gboardw.hook

import com.ez.gboardw.engine.NativeEngine
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

internal data class SuggestionItem(
    val text: String,
    val isNextWord: Boolean,
    val isPrimary: Boolean = false,
)

/**
 * Tap-only Laban-style Vietnamese suggestion engine with 3-tier next-word layering:
 * 1. Personal user bigrams (bounded LRU overlay, anti-poisoned, single ordered daemon worker).
 * 2. Merged 607-key curated conversational & proper-noun table (post-Space & mid-word casing).
 * 3. Build-time immutable native Vietnamese bigram table (~3,453 prev words, zero-lock .rodata).
 */
internal class VietnamesePredictor(private val storageFile: File? = null) {
    // True access-order LRU map; every access/mutation is guarded by synchronized(userBigrams).
    private val userBigrams = LinkedHashMap<String, LinkedHashMap<String, Int>>(64, 0.75f, true)
    private var dirtyCount = 0
    @Volatile private var loaded = storageFile == null
    private val persistPending = AtomicBoolean(false)
    private val loadFuture: Future<*>? = storageFile?.let { file ->
        ioExecutor.submit { loadUserBigrams(file) }
    }

    /** Submits a lightweight background I/O task onto the single ordered daemon executor. */
    fun submitBackground(task: () -> Unit) {
        ioExecutor.execute { runCatching(task) }
    }

    /** Waits for initial background load to complete (test/sync barrier only; never called by suggest). */
    internal fun awaitLoaded() {
        if (!loaded) {
            runCatching { loadFuture?.get() }
        }
    }

    fun suggest(currentWord: String, prevWord: String, maxResults: Int = 6): List<SuggestionItem> {
        if (maxResults <= 0) return emptyList()
        val prevTrim = prevWord.trim()
        val prevLower = prevTrim.lowercase(VI_LOCALE)
        if (currentWord.isEmpty()) {
            if (prevLower.isEmpty()) return emptyList()
            return nextWords(prevTrim, prevLower, maxResults).mapIndexed { idx, w ->
                SuggestionItem(w, isNextWord = true, isPrimary = idx == 0)
            }
        }
        val nativeCandidates = runCatching { NativeEngine.suggest(currentWord, maxOf(maxResults * 2, 12)) }
            .getOrDefault(emptyArray())
        if (nativeCandidates.isEmpty()) return emptyList()

        val nextForPrev = if (prevLower.isNotEmpty()) nextWordRankMap(prevLower) else emptyMap()
        val lowerCurrent = currentWord.lowercase(VI_LOCALE)
        val currentHasAccent = hasAccentChar(lowerCurrent)

        // Re-rank with bigram context boost while keeping credible exact accented words protected.
        val ranked = nativeCandidates.mapIndexed { idx, cand ->
            val baseRank = (nativeCandidates.size - idx) * 10
            val exactShield = if (idx == 0 && currentHasAccent && cand == lowerCurrent) 200 else 0
            val bigramBoost = nextForPrev[cand] ?: 0
            cand to (baseRank + exactShield + bigramBoost)
        }.sortedByDescending { it.second }
            .map { formatMidWord(prevTrim, prevLower, it.first, currentWord) }
            .distinct()
            .take(maxResults)

        return ranked.mapIndexed { idx, word ->
            val primary = idx == 0 && word.lowercase(VI_LOCALE) != lowerCurrent
            SuggestionItem(word, isNextWord = false, isPrimary = primary)
        }
    }

    fun recordPair(prevWord: String, word: String) {
        val prev = prevWord.trim().lowercase(VI_LOCALE)
        val next = word.trim().lowercase(VI_LOCALE)
        if (!isValidWord(prev) || !isValidWord(next)) return
        var shouldPersist = false
        synchronized(userBigrams) {
            val map = userBigrams.getOrPut(prev) { LinkedHashMap() }
            map[next] = addCountSaturated(map[next] ?: 0, 1)
            if (map.size > MAX_NEXT_PER_WORD) {
                val weakest = map.entries.minByOrNull { it.value }?.key
                if (weakest != null) map.remove(weakest)
            }
            while (userBigrams.size > MAX_USER_KEYS) {
                val lru = userBigrams.keys.firstOrNull() ?: break
                userBigrams.remove(lru)
            }
            if (++dirtyCount >= 8) {
                shouldPersist = true
            }
        }
        if (shouldPersist) {
            schedulePersist()
        }
    }

    fun flush() {
        if (storageFile == null) return
        // Single FIFO ioExecutor guarantees loadUserBigrams() completes before this flush runs.
        runCatching {
            ioExecutor.submit {
                persistPending.set(false)
                val snapshot = synchronized(userBigrams) {
                    if (!loaded || dirtyCount <= 0) return@submit
                    dirtyCount = 0
                    snapshotBigramsLocked()
                }
                writeSnapshot(snapshot)
            }.get()
        }
    }

    fun flushAsync() {
        val hasDirty = synchronized(userBigrams) { dirtyCount > 0 }
        if (hasDirty) schedulePersist()
    }

    private fun schedulePersist() {
        if (storageFile == null) return
        if (!persistPending.compareAndSet(false, true)) return
        ioExecutor.execute {
            persistPending.set(false)
            // Single FIFO ioExecutor guarantees initial load & merge finished before any write.
            val snapshot = synchronized(userBigrams) {
                if (!loaded || dirtyCount <= 0) return@execute
                dirtyCount = 0
                snapshotBigramsLocked()
            }
            writeSnapshot(snapshot)
        }
    }

    private fun nextWordRankMap(prevLower: String): Map<String, Int> {
        val scores = HashMap<String, Int>()
        // Layer 3: Immutable native bigram fallback for thousands of words outside CURATED_NEXT.
        val nativeNext = runCatching { NativeEngine.nextWords(prevLower, 3) }.getOrDefault(emptyArray())
        for (i in nativeNext.indices) {
            scores[nativeNext[i]] = 55 - i * 10
        }
        // Layer 2: Curated conversational & compound bigrams.
        CURATED_NEXT[prevLower]?.forEachIndexed { idx, w ->
            scores[w] = maxOf(scores[w] ?: 0, 120 - idx * 12)
        }
        // Layer 1: Personal user bigrams with anti-poison weighting.
        synchronized(userBigrams) {
            userBigrams[prevLower]?.forEach { (w, count) ->
                val bonus = if (count <= 1) 35 else 70 + minOf(count, 20) * 6
                scores[w] = maxOf(scores[w] ?: 0, bonus)
            }
        }
        return scores
    }

    private fun nextWords(prevRaw: String, prevLower: String, maxResults: Int): List<String> {
        val scores = LinkedHashMap<String, Int>()
        // Layer 2: Curated conversational & proper-noun bigrams.
        CURATED_NEXT[prevLower]?.forEachIndexed { idx, w ->
            val cur = 150 - idx * 10
            scores[w] = maxOf(scores[w] ?: 0, cur)
        }
        // Capitalized proper-noun trigger (e.g. "Nha " -> "Trang", "Cần " -> "Thơ", "Bình " -> "Dương").
        if (prevRaw.isNotEmpty() && Character.isUpperCase(prevRaw[0])) {
            CAPITALIZED_PROPER_BOOST[prevLower]?.let { target ->
                scores[target] = maxOf(scores[target] ?: 0, 160)
            }
        }
        // Layer 3: Immutable build-time native Vietnamese bigrams fill remaining slots & cover tail words.
        val nativeNext = runCatching { NativeEngine.nextWords(prevLower, maxResults) }
            .getOrDefault(emptyArray())
        for (i in nativeNext.indices) {
            val w = nativeNext[i]
            val nativeScore = 105 - i * 8
            scores[w] = maxOf(scores[w] ?: 0, nativeScore)
        }
        // Layer 1: Personal user bigrams (anti-poisoned: count == 1 stays below curated #1 and native #1).
        synchronized(userBigrams) {
            userBigrams[prevLower]?.entries
                ?.sortedByDescending { it.value }
                ?.forEach { (w, count) ->
                    val userScore = when {
                        count <= 1 -> 90
                        count == 2 -> 125
                        else -> 140 + minOf(count - 3, 15) * 15
                    }
                    scores[w] = maxOf(scores[w] ?: 0, userScore)
                }
        }
        if (scores.isEmpty()) return emptyList()
        val prevAllCaps = isAllCaps(prevRaw)
        return scores.entries
            .sortedByDescending { it.value }
            .take(maxResults)
            .map {
                val formatted = formatNextWord(prevLower, it.key)
                if (prevAllCaps) formatted.uppercase(VI_LOCALE) else formatted
            }
    }

    private fun formatNextWord(prevLower: String, next: String): String {
        PROPER_SECOND_WORD[prevLower]?.get(next)?.let { return it }
        return next
    }

    private fun formatMidWord(prevRaw: String, prevLower: String, candidate: String, typed: String): String {
        val cased = matchCase(candidate, typed)
        if (prevLower.isEmpty() || typed.any(Char::isUpperCase)) return cased
        if (isProperPlacePair(prevLower, candidate)) {
            return titleCaseVi(candidate)
        }
        if (prevRaw.isNotEmpty() && Character.isUpperCase(prevRaw[0])) {
            PROPER_SECOND_WORD[prevLower]?.get(candidate)?.let { return it }
        }
        return cased
    }

    private fun loadUserBigrams(file: File) {
        try {
            if (!file.isFile || file.length() > 524_288) return
            val loadedEntries = ArrayList<Triple<String, String, Int>>()
            runCatching {
                file.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val parts = line.split('\t')
                        if (parts.size == 3) {
                            val prev = parts[0].trim().lowercase(VI_LOCALE)
                            val next = parts[1].trim().lowercase(VI_LOCALE)
                            val count = parts[2].toIntOrNull() ?: return@forEach
                            if (count > 0 && isValidWord(prev) && isValidWord(next)) {
                                loadedEntries.add(Triple(prev, next, count.coerceAtMost(MAX_PAIR_COUNT)))
                            }
                        }
                    }
                }
            }
            if (loadedEntries.isNotEmpty()) {
                synchronized(userBigrams) {
                    // Snapshot any pairs recorded before initial disk load finished so they remain
                    // MRU after loading older disk entries and are never evicted by MAX_USER_KEYS.
                    val inMemory = LinkedHashMap<String, LinkedHashMap<String, Int>>(userBigrams.size)
                    userBigrams.forEach { (k, v) -> inMemory[k] = LinkedHashMap(v) }
                    userBigrams.clear()
                    for ((prev, next, count) in loadedEntries) {
                        val map = userBigrams.getOrPut(prev) { LinkedHashMap() }
                        map[next] = addCountSaturated(map[next] ?: 0, count)
                        if (map.size > MAX_NEXT_PER_WORD) {
                            val weakest = map.entries.minByOrNull { it.value }?.key
                            if (weakest != null) map.remove(weakest)
                        }
                    }
                    inMemory.forEach { (prev, nexts) ->
                        val map = userBigrams.getOrPut(prev) { LinkedHashMap() }
                        nexts.forEach { (next, count) ->
                            map[next] = addCountSaturated(map[next] ?: 0, count)
                            if (map.size > MAX_NEXT_PER_WORD) {
                                val weakest = map.entries.minByOrNull { it.value }?.key
                                if (weakest != null) map.remove(weakest)
                            }
                        }
                    }
                    while (userBigrams.size > MAX_USER_KEYS) {
                        val lru = userBigrams.keys.firstOrNull() ?: break
                        userBigrams.remove(lru)
                    }
                }
            }
        } finally {
            synchronized(userBigrams) { loaded = true }
        }
    }

    private fun snapshotBigramsLocked(): List<String> {
        val lines = ArrayList<String>()
        userBigrams.forEach { (prev, nexts) ->
            nexts.forEach { (next, count) ->
                lines.add("$prev	$next	$count")
            }
        }
        return lines
    }

    private fun writeSnapshot(lines: List<String>) {
        val file = storageFile ?: return
        runCatching {
            val parent = file.absoluteFile.parentFile!!
            parent.mkdirs()
            val temp = Files.createTempFile(parent.toPath(), "${file.name}.", ".new").toFile()
            try {
                FileOutputStream(temp).use { fos ->
                    val out = fos.bufferedWriter(Charsets.UTF_8)
                    lines.forEach { line ->
                        out.write(line)
                        out.newLine()
                    }
                    out.flush()
                    fos.fd.sync()
                }
                atomicReplace(temp, file)
            } catch (error: Throwable) {
                runCatching { temp.delete() }
                throw error
            }
        }
    }

    companion object {
        private val VI_LOCALE = Locale.forLanguageTag("vi")
        internal const val MAX_USER_KEYS = 400
        private const val MAX_NEXT_PER_WORD = 8
        internal const val MAX_PAIR_COUNT = 1_000_000

        private fun isValidWord(word: String): Boolean =
            word.length in 1..20 &&
                word.any(Char::isLetter) &&
                word.none { it == '\t' || it == '\n' || it == '\r' }

        private fun addCountSaturated(current: Int, delta: Int): Int {
            val sum = current.toLong() + delta.toLong()
            return sum.coerceIn(1L, MAX_PAIR_COUNT.toLong()).toInt()
        }

        private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "GboardWBigramIO").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }

        private fun hasAccentChar(word: String): Boolean {
            for (i in 0 until word.length) {
                if (word[i].code >= 0x0080) return true
            }
            return false
        }

        private fun isAllCaps(word: String): Boolean {
            var letterCount = 0
            for (i in 0 until word.length) {
                val ch = word[i]
                if (Character.isLetter(ch)) {
                    if (!Character.isUpperCase(ch)) return false
                    letterCount++
                }
            }
            return letterCount >= 2
        }

        private fun titleCaseVi(word: String): String =
            if (word.isEmpty()) word else word.substring(0, 1).uppercase(VI_LOCALE) + word.substring(1)

        internal fun matchCase(candidate: String, typed: String): String {
            if (typed.isEmpty() || candidate.isEmpty()) return candidate
            var letterCount = 0
            var allUpper = true
            for (i in 0 until typed.length) {
                val c = typed[i]
                if (Character.isLetter(c)) {
                    letterCount++
                    if (!Character.isUpperCase(c)) allUpper = false
                }
            }
            if (letterCount == 0) return candidate
            if (letterCount >= 2 && allUpper) {
                return candidate.uppercase(VI_LOCALE)
            }
            if (Character.isUpperCase(typed[0])) {
                return titleCaseVi(candidate)
            }
            return candidate
        }

        private fun isProperPlacePair(prevLower: String, next: String): Boolean = when (prevLower) {
            "việt" -> next == "nam"
            "hà" -> next == "nội" || next == "tĩnh" || next == "nam" || next == "giang"
            "đà" -> next == "nẵng" || next == "lạt"
            "hồ" -> next == "chí"
            "chí" -> next == "minh"
            "sài" -> next == "gòn"
            "nha" -> next == "trang"
            "hải" -> next == "phòng" || next == "dương"
            "vũng" -> next == "tàu"
            "phú" -> next == "quốc" || next == "thọ" || next == "yên"
            "hội" -> next == "an"
            "nhật" -> next == "bản"
            "hàn" -> next == "quốc"
            "trung" -> next == "quốc"
            "cần" -> next == "thơ"
            "đồng" -> next == "nai" || next == "tháp"
            "bình" -> next == "dương" || next == "định"
            "thanh" -> next == "hóa"
            "nghệ" -> next == "an"
            "quảng" -> next == "ninh" || next == "nam" || next == "ngãi"
            "thái" -> next == "lan" || next == "bình" || next == "nguyên"
            else -> false
        }

        private val CAPITALIZED_PROPER_BOOST: Map<String, String> = mapOf(
            "nha" to "trang",
            "cần" to "thơ",
            "bình" to "dương",
            "đồng" to "nai",
            "hội" to "an",
            "thanh" to "hóa",
            "nghệ" to "an",
            "quảng" to "ninh",
            "hải" to "phòng",
            "phú" to "quốc",
            "vũng" to "tàu",
            "thái" to "lan",
        )

        private val PROPER_SECOND_WORD: Map<String, Map<String, String>> = mapOf(
            "việt" to mapOf("nam" to "Nam"),
            "tiếng" to mapOf(
                "việt" to "Việt", "anh" to "Anh", "trung" to "Trung",
                "nhật" to "Nhật", "hàn" to "Hàn", "pháp" to "Pháp",
                "nga" to "Nga", "đức" to "Đức",
            ),
            "người" to mapOf(
                "việt" to "Việt", "anh" to "Anh", "trung" to "Trung",
                "nhật" to "Nhật", "hàn" to "Hàn", "mỹ" to "Mỹ", "pháp" to "Pháp",
            ),
            "hà" to mapOf("nội" to "Nội", "tĩnh" to "Tĩnh", "nam" to "Nam", "giang" to "Giang"),
            "hồ" to mapOf("chí" to "Chí"),
            "chí" to mapOf("minh" to "Minh"),
            "sài" to mapOf("gòn" to "Gòn"),
            "đà" to mapOf("nẵng" to "Nẵng", "lạt" to "Lạt"),
            "nha" to mapOf("trang" to "Trang"),
            "hải" to mapOf("phòng" to "Phòng", "dương" to "Dương"),
            "cần" to mapOf("thơ" to "Thơ"),
            "vũng" to mapOf("tàu" to "Tàu"),
            "phú" to mapOf("quốc" to "Quốc", "thọ" to "Thọ", "yên" to "Yên"),
            "hội" to mapOf("an" to "An"),
            "bình" to mapOf("dương" to "Dương", "định" to "Định"),
            "đồng" to mapOf("nai" to "Nai", "tháp" to "Tháp"),
            "thanh" to mapOf("hóa" to "Hóa"),
            "nghệ" to mapOf("an" to "An"),
            "quảng" to mapOf("ninh" to "Ninh", "nam" to "Nam", "ngãi" to "Ngãi"),
            "nhật" to mapOf("bản" to "Bản"),
            "hàn" to mapOf("quốc" to "Quốc"),
            "trung" to mapOf("quốc" to "Quốc"),
            "thái" to mapOf("lan" to "Lan", "bình" to "Bình", "nguyên" to "Nguyên"),
        )

        // Merged 607-key curated Vietnamese compound-word & conversational next-word table (unique keys).
        internal val CURATED_NEXT: Map<String, List<String>> = mapOf(
            "việt" to listOf("nam", "ngữ", "hóa", "kiều"),
            "tiếng" to listOf("việt", "anh", "trung", "nhật", "hàn", "nói", "cười", "ồn"),
            "cảm" to listOf("ơn", "thấy", "giác", "xúc", "tình", "ứng"),
            "xin" to listOf("chào", "lỗi", "phép", "cảm", "mời", "chúc"),
            "chào" to listOf("bạn", "mọi", "anh", "chị", "em", "buổi"),
            "không" to listOf("có", "thể", "biết", "được", "phải", "sao", "cần", "còn"),
            "đang" to listOf("làm", "đi", "ở", "có", "chờ", "học", "xem", "bị"),
            "đã" to listOf("có", "làm", "đi", "được", "từng", "xong", "nói", "thấy"),
            "sẽ" to listOf("có", "làm", "đi", "được", "không", "là", "giúp", "cố"),
            "có" to listOf("thể", "không", "một", "nhiều", "người", "vẻ", "lẽ", "gì"),
            "được" to listOf("không", "rồi", "mà", "nhiều", "chưa", "gọi", "dùng"),
            "rất" to listOf("nhiều", "tốt", "vui", "đẹp", "hay", "quan", "nhanh", "khó"),
            "quá" to listOf("trời", "nhiều", "trình", "khứ", "tốt", "nhanh"),
            "nhiều" to listOf("người", "lắm", "thứ", "lần", "năm", "hơn", "nhất"),
            "mọi" to listOf("người", "thứ", "chuyện", "lúc", "nơi", "việc"),
            "người" to listOf("ta", "yêu", "dùng", "khác", "nhà", "quen", "bạn", "việt"),
            "bạn" to listOf("bè", "thân", "ơi", "có", "đang", "nhé", "ấy"),
            "tôi" to listOf("không", "đang", "đã", "muốn", "nghĩ", "cũng", "sẽ", "thấy"),
            "mình" to listOf("không", "đang", "đã", "cũng", "muốn", "nghĩ", "sẽ", "thấy"),
            "anh" to listOf("em", "ấy", "ơi", "chị", "có", "đang", "hùng", "trai"),
            "em" to listOf("ơi", "bé", "ấy", "có", "đang", "không", "nhé", "gái"),
            "chị" to listOf("em", "ấy", "ơi", "gái", "có", "đang"),
            "chúng" to listOf("ta", "tôi", "mình", "nó"),
            "hôm" to listOf("nay", "qua", "kia", "sau", "trước"),
            "ngày" to listOf("mai", "nay", "xưa", "hôm", "càng", "tháng", "kia"),
            "tuần" to listOf("này", "sau", "trước", "tới", "lễ"),
            "tháng" to listOf("này", "sau", "trước", "tới", "giêng"),
            "năm" to listOf("nay", "ngoái", "sau", "trước", "mới", "học"),
            "thời" to listOf("gian", "tiết", "điểm", "kỳ", "đại", "trang"),
            "công" to listOf("việc", "ty", "nghệ", "tác", "an", "nhân", "trình", "bằng"),
            "làm" to listOf("việc", "gì", "sao", "ơn", "quen", "được", "chủ", "thế"),
            "học" to listOf("sinh", "tập", "viện", "bổng", "hỏi", "phí", "bài", "trò"),
            "sinh" to listOf("viên", "nhật", "sống", "học", "hoạt", "ra", "sản"),
            "gia" to listOf("đình", "nhập", "tăng", "vị", "tộc", "sản", "dụng"),
            "cuộc" to listOf("sống", "đời", "gọi", "họp", "chơi", "thi", "chiến"),
            "vấn" to listOf("đề", "đáp", "an"),
            "điều" to listOf("kiện", "khiển", "chỉnh", "tra", "trị", "đó", "này"),
            "thông" to listOf("tin", "báo", "minh", "thường", "qua", "cảm", "số"),
            "hệ" to listOf("thống", "quả", "số", "lụy"),
            "chương" to listOf("trình", "mục"),
            "ứng" to listOf("dụng", "viên", "xử", "phó", "cử"),
            "điện" to listOf("thoại", "tử", "lực", "ảnh", "toán", "áp"),
            "máy" to listOf("tính", "bay", "ảnh", "lạnh", "giặt", "chủ", "móc"),
            "phần" to listOf("mềm", "cứng", "trăm", "thưởng", "lớn", "nào"),
            "bảo" to listOf("mật", "vệ", "hành", "hiểm", "đảm", "trì", "quản"),
            "tài" to listOf("khoản", "liệu", "chính", "sản", "năng", "xế"),
            "sản" to listOf("phẩm", "xuất", "lượng"),
            "dịch" to listOf("vụ", "bệnh", "chuyển", "thuật"),
            "khách" to listOf("hàng", "sạn", "mời", "quan", "du"),
            "nhân" to listOf("viên", "dân", "sự", "vật", "tạo", "lực", "loại"),
            "trường" to listOf("hợp", "học", "đại", "quay"),
            "kết" to listOf("quả", "nối", "thúc", "hợp", "bạn", "hôn", "luận"),
            "phát" to listOf("triển", "hiện", "hành", "sóng", "biểu", "sinh", "động"),
            "sử" to listOf("dụng", "lý", "học"),
            "xử" to listOf("lý", "phạt", "trí"),
            "quản" to listOf("lý", "trị", "gia"),
            "thực" to listOf("hiện", "tế", "phẩm", "hành", "sự", "tập"),
            "chính" to listOf("xác", "thức", "sách", "phủ", "trị", "quyền"),
            "quan" to listOf("trọng", "tâm", "hệ", "sát", "điểm", "niệm"),
            "đặc" to listOf("biệt", "điểm", "sản", "trưng", "quyền"),
            "tự" to listOf("động", "nhiên", "do", "tin", "hào", "mình", "sự"),
            "bình" to listOf("thường", "an", "yên", "luận", "tĩnh", "chọn", "dương"),
            "hạnh" to listOf("phúc", "kiểm"),
            "sức" to listOf("khỏe", "mạnh", "hút", "chịu", "ép"),
            "bệnh" to listOf("viện", "nhân", "tật", "án"),
            "thành" to listOf("công", "phố", "viên", "phần", "lập", "tích", "thật"),
            "tình" to listOf("hình", "yêu", "cảm", "trạng", "huống", "bạn", "nguyện"),
            "cơ" to listOf("hội", "bản", "sở", "thể", "quan", "chế", "cấu"),
            "khả" to listOf("năng", "thi", "quan", "nghi"),
            "hiện" to listOf("tại", "nay", "đại", "tượng", "thực", "trạng"),
            "tương" to listOf("lai", "tự", "tác", "đối", "ứng", "đương"),
            "nguyên" to listOf("nhân", "tắc", "liệu", "bản", "vẹn", "tử"),
            "hoạt" to listOf("động", "hình", "bát", "chất"),
            "động" to listOf("vật", "lực", "cơ", "tác", "viên", "từ"),
            "nội" to listOf("dung", "thất", "bộ", "khoa", "thành"),
            "ngoại" to listOf("ngữ", "hình", "giao", "tệ", "thương", "ô"),
            "như" to listOf("thế", "vậy", "là", "nhau", "cũ", "thường", "ý"),
            "nhưng" to listOf("mà", "vẫn", "không", "lại", "có", "thực"),
            "tuy" to listOf("nhiên", "vậy", "rằng", "thế"),
            "vì" to listOf("vậy", "thế", "sao", "mình", "không", "có"),
            "bởi" to listOf("vì", "vậy", "thế"),
            "nên" to listOf("không", "làm", "đi", "có", "chọn", "dùng"),
            "nếu" to listOf("như", "không", "có", "bạn", "muốn", "được"),
            "khi" to listOf("nào", "đó", "mà", "bạn", "không", "có"),
            "trong" to listOf("khi", "đó", "nhà", "nước", "lúc", "cuộc", "vòng"),
            "ngoài" to listOf("ra", "trời", "đời", "nước", "kia"),
            "trước" to listOf("khi", "đây", "tiên", "hết", "đó", "mắt"),
            "sau" to listOf("khi", "đó", "này", "đây", "cùng"),
            "giữa" to listOf("trưa", "đêm", "chừng", "hai", "các"),
            "cùng" to listOf("nhau", "với", "lúc", "đi", "làm"),
            "chỉ" to listOf("có", "cần", "là", "muốn", "đạo", "tiêu", "số"),
            "vẫn" to listOf("còn", "đang", "chưa", "không", "là", "có"),
            "chưa" to listOf("có", "biết", "được", "xong", "từng", "thấy", "đi"),
            "luôn" to listOf("luôn", "có", "được", "nhé", "nha", "là", "rồi", "nhớ"),
            "cũng" to listOf("được", "không", "có", "là", "như", "vậy", "rất"),
            "lại" to listOf("không", "có", "đi", "làm", "càng", "như"),
            "thì" to listOf("sao", "có", "không", "phải", "tốt", "làm", "đi"),
            "mà" to listOf("không", "còn", "lại", "sao", "cũng", "có"),
            "là" to listOf("gì", "một", "người", "do", "vì", "sao", "được"),
            "đi" to listOf("làm", "học", "chơi", "ăn", "ngủ", "về", "đâu", "du"),
            "ăn" to listOf("cơm", "sáng", "trưa", "tối", "uống", "vặt", "mừng"),
            "uống" to listOf("nước", "cà", "trà", "bia", "rượu", "thuốc"),
            "cà" to listOf("phê", "chua", "tím", "ri"),
            "trà" to listOf("sữa", "đá", "xanh", "đào", "chanh"),
            "bánh" to listOf("mì", "ngọt", "kem", "bao", "chưng", "cuốn", "xèo"),
            "hà" to listOf("nội", "tĩnh", "nam", "giang"),
            "hồ" to listOf("chí", "sơ", "bơi", "nước"),
            "chí" to listOf("minh", "hướng", "khí"),
            "sài" to listOf("gòn"),
            "đà" to listOf("nẵng", "lạt"),
            "hải" to listOf("phòng", "sản", "quân", "đảo", "quan", "dương"),
            "vũng" to listOf("tàu"),
            "phú" to listOf("quốc", "thọ", "yên", "nhuận", "quý"),
            "hội" to listOf("an", "nghị", "thảo", "viên", "đồng"),
            "đồng" to listOf("ý", "hồ", "nghiệp", "thời", "nai", "bằng", "tiền", "bào"),
            "thanh" to listOf("toán", "niên", "hóa", "bình", "tra", "lịch", "xuân"),
            "nghệ" to listOf("thuật", "an", "sĩ"),
            "quảng" to listOf("cáo", "ninh", "nam", "ngãi", "trường"),
            "muốn" to listOf("đi", "làm", "ăn", "biết", "hỏi", "nói", "xem", "mua"),
            "biết" to listOf("không", "được", "chưa", "rồi", "bao", "ơn", "đâu"),
            "thích" to listOf("nhất", "ăn", "đi", "xem", "nghe", "lắm", "hợp"),
            "nghĩ" to listOf("là", "rằng", "đến", "về", "lại", "sao"),
            "thấy" to listOf("rất", "không", "có", "được", "sao", "vui", "hơi"),
            "nói" to listOf("chuyện", "rằng", "với", "là", "gì", "thật", "dối"),
            "xem" to listOf("phim", "xét", "lại", "thử", "sao", "có"),
            "nghe" to listOf("nhạc", "nói", "thấy", "gọi", "kỹ"),
            "chơi" to listOf("game", "với", "đi", "nhạc", "thể"),
            "mua" to listOf("sắm", "hàng", "bán", "đồ", "về", "ở"),
            "gửi" to listOf("cho", "lại", "anh", "em", "bạn", "tin", "đi"),
            "nhắn" to listOf("tin", "cho", "lại", "nhủ"),
            "gọi" to listOf("điện", "cho", "là", "lại", "tên"),
            "giúp" to listOf("đỡ", "mình", "em", "anh", "bạn", "ích"),
            "cần" to listOf("thiết", "phải", "có", "làm", "gì", "giúp", "thơ"),
            "phải" to listOf("không", "làm", "có", "đi", "biết", "chăng"),
            "hết" to listOf("rồi", "sức", "mình", "hạn", "thảy"),
            "xong" to listOf("rồi", "chưa", "việc", "xuôi"),
            "đúng" to listOf("rồi", "không", "là", "đắn", "giờ", "hạn"),
            "ok" to listOf("bạn", "nhé", "luôn", "rồi", "anh", "em"),
            "nhé" to listOf("bạn", "anh", "em", "mọi"),
            "nha" to listOf("bạn", "anh", "em", "trang", "khoa"),
            "chúc" to listOf("mừng", "bạn", "ngủ", "anh", "em", "sức"),
            "mừng" to listOf("sinh", "năm", "thọ", "quá"),
            "ngủ" to listOf("ngon", "chưa", "sớm", "trưa", "quên"),
            "buổi" to listOf("sáng", "trưa", "chiều", "tối", "học", "họp"),
            "sáng" to listOf("nay", "mai", "sớm", "tạo", "kiến"),
            "tối" to listOf("nay", "qua", "mai", "đa", "thiểu", "ưu"),
            "chiều" to listOf("nay", "mai", "qua", "cao", "dài", "rộng"),
            "cuối" to listOf("tuần", "cùng", "năm", "tháng", "ngày"),
            "đầu" to listOf("tiên", "tư", "tuần", "tháng", "năm", "óc"),
            "tiếp" to listOf("tục", "theo", "nhận", "xúc", "cận", "đón"),
            "bắt" to listOf("đầu", "buộc", "gặp", "tay", "chước"),
            "kỳ" to listOf("thi", "nghỉ", "vọng", "lạ", "tích"),
            "hình" to listOf("ảnh", "như", "thức", "dáng", "học"),
            "video" to listOf("này", "call", "mới"),
            "tất" to listOf("cả", "nhiên", "yếu"),
            "một" to listOf("số", "chút", "ít", "vài", "cách", "lần", "người", "ngày"),
            "hai" to listOf("người", "bên", "lần", "ngày", "năm", "tháng"),
            "từng" to listOf("bước", "ngày", "người", "lần", "có"),
            "đều" to listOf("được", "có", "là", "rất", "không", "đặn"),
            "cả" to listOf("nhà", "hai", "ngày", "đời", "nước", "thế"),
            "thế" to listOf("giới", "nào", "này", "hệ", "mạnh", "nên"),
            "vậy" to listOf("nên", "thì", "à", "sao", "nhé", "là"),
            "sao" to listOf("vậy", "thế", "không", "lại", "được", "rồi"),
            "đâu" to listOf("rồi", "vậy", "đó", "có", "phải"),
            "nào" to listOf("đó", "cũng", "vậy", "nhỉ", "rồi"),
            "này" to listOf("nhé", "không", "có", "rất", "là", "đi"),
            "kia" to listOf("kìa", "rồi", "là"),
            "đó" to listOf("là", "không", "rồi", "nhé", "mà"),
            "đây" to listOf("là", "nè", "rồi", "nhé", "mà"),
            "rồi" to listOf("nhé", "mà", "đó", "à", "sao", "còn"),
            "hơi" to listOf("bị", "khó", "lâu", "nhiều", "mệt", "lạnh", "nóng"),
            "cứ" to listOf("làm", "đi", "từ", "để", "như", "bình"),
            "đừng" to listOf("có", "lo", "quên", "làm", "nói", "đi"),
            "hãy" to listOf("cùng", "thử", "chọn", "giữ", "nhớ", "để"),
            "về" to listOf("nhà", "vấn", "sau", "việc", "đây", "quê"),
            "tới" to listOf("nơi", "đây", "rồi", "giờ", "lượt"),
            "đến" to listOf("nơi", "khi", "giờ", "đây", "từ", "với"),
            "từ" to listOf("trước", "đó", "nay", "lâu", "vựng", "điển"),
            "theo" to listOf("dõi", "sau", "mình", "như", "kịp"),
            "dành" to listOf("cho", "riêng", "thời"),
            "dùng" to listOf("để", "cho", "được", "thử", "ngay"),
            "chọn" to listOf("lọc", "lựa", "một", "cái"),
            "tìm" to listOf("kiếm", "hiểu", "thấy", "cách", "ra"),
            "chia" to listOf("sẻ", "tay", "nhau", "ra", "đều"),
            "thay" to listOf("đổi", "thế", "vì", "mặt"),
            "cập" to listOf("nhật", "bến"),
            "tải" to listOf("về", "xuống", "lên"),
            "đăng" to listOf("nhập", "ký", "tải", "bài", "xuất"),
            "mật" to listOf("khẩu", "mã", "ong", "thiết"),
            "địa" to listOf("chỉ", "điểm", "phương", "lý", "cầu"),
            "số" to listOf("điện", "lượng", "liệu", "hiệu", "tài"),
            "họ" to listOf("tên", "hàng", "cũng", "không", "đang"),
            "tên" to listOf("là", "gì", "tuổi", "gọi"),
            "trả" to listOf("lời", "tiền", "lại", "góp", "thù"),
            "câu" to listOf("hỏi", "trả", "chuyện", "nói", "lạc"),
            "ý" to listOf("kiến", "nghĩa", "tưởng", "định", "thức", "muốn"),
            "sự" to listOf("kiện", "thật", "việc", "nghiệp", "khác", "cố"),
            "chất" to listOf("lượng", "liệu", "xám"),
            "giá" to listOf("trị", "cả", "thành", "tiền", "rẻ"),
            "tiền" to listOf("bạc", "mặt", "lương", "thưởng", "cọc", "tệ"),
            "tốc" to listOf("độ", "hành"),
            "nhanh" to listOf("chóng", "lên", "quá", "hơn", "nhất"),
            "chậm" to listOf("rãi", "trễ", "lại", "quá", "hơn"),
            "dễ" to listOf("dàng", "thương", "hiểu", "chịu", "dùng"),
            "khó" to listOf("khăn", "chịu", "hiểu", "tính", "lắm"),
            "mới" to listOf("nhất", "đây", "vừa", "làm", "có", "mẻ"),
            "lớn" to listOf("nhất", "hơn", "lên", "mạnh"),
            "nhỏ" to listOf("nhất", "hơn", "bé", "nhắn"),
            "tốt" to listOf("nhất", "hơn", "đẹp", "lắm", "bụng", "nghiệp"),
            "đẹp" to listOf("quá", "lắm", "nhất", "trai", "gái", "mắt"),
            "vui" to listOf("vẻ", "lòng", "quá", "mừng", "chơi", "tính"),
            "buồn" to listOf("ngủ", "cười", "chán", "bã", "lòng"),
            "yêu" to listOf("thương", "thích", "cầu", "quý", "đời"),
            "nhớ" to listOf("nhà", "em", "anh", "bạn", "kỹ", "lại"),
            "quên" to listOf("mất", "rồi", "đi", "mật"),
            "chắc" to listOf("chắn", "là", "không", "có", "chưa"),
            "đợi" to listOf("một", "chút", "em", "anh", "bạn", "xíu"),
            "chờ" to listOf("đợi", "một", "chút", "xíu", "nhé"),
            "xíu" to listOf("nhé", "nha", "nữa"),
            "chút" to listOf("nhé", "nữa", "thôi", "xíu"),
            "thôi" to listOf("nhé", "mà", "đi", "bỏ", "rồi"),
            "với" to listOf("nhau", "mình", "bạn", "anh", "em", "tôi", "người", "các"),
            "cho" to listOf("mình", "anh", "em", "bạn", "tôi", "phép", "biết", "nên"),
            "của" to listOf("mình", "bạn", "tôi", "anh", "em", "người", "nhà", "chúng"),
            "những" to listOf("người", "gì", "điều", "thứ", "ngày", "năm", "lúc", "cái"),
            "các" to listOf("bạn", "anh", "em", "nhà", "nước", "loại", "công", "món"),
            "để" to listOf("làm", "xem", "mình", "anh", "em", "có", "ý", "cho"),
            "tại" to listOf("sao", "vì", "đây", "nhà", "nơi", "thời", "chỗ", "đó"),
            "ở" to listOf("đâu", "nhà", "đây", "đó", "lại", "bên", "trong", "trên"),
            "bị" to listOf("lỗi", "ốm", "đau", "bệnh", "hỏng", "mất", "sao", "kẹt"),
            "bây" to listOf("giờ"),
            "giờ" to listOf("này", "rồi", "làm", "mới", "còn", "đi", "học", "hành"),
            "lúc" to listOf("nào", "đó", "này", "trước", "sau", "đầu", "mới"),
            "bao" to listOf("nhiêu", "giờ", "lâu", "gồm", "bọc", "quanh"),
            "mấy" to listOf("giờ", "ngày", "người", "cái", "đứa", "lần", "năm", "thứ"),
            "vừa" to listOf("mới", "xong", "đi", "về", "đủ", "phải", "lúc", "rồi"),
            "sắp" to listOf("xếp", "tới", "đến", "xong", "có", "đi", "rồi"),
            "chuẩn" to listOf("bị", "xác", "mực", "hóa", "rồi"),
            "bận" to listOf("rộn", "quá", "lắm", "việc", "rồi", "không"),
            "rảnh" to listOf("không", "rỗi", "thì", "lúc", "chưa", "nhé", "rồi", "quá"),
            "lên" to listOf("đây", "trên", "mạng", "kế", "lịch", "đường", "tiếng", "xuống"),
            "xuống" to listOf("đây", "dưới", "phố", "xe", "hàng", "cấp", "đường"),
            "ra" to listOf("ngoài", "mắt", "sao", "đời", "vào", "đây", "chơi", "đi"),
            "vào" to listOf("nhà", "trong", "lúc", "ngày", "đây", "xem", "được", "đó"),
            "qua" to listOf("lại", "đây", "ngày", "đời", "trời", "mạng", "nhà", "đó"),
            "lấy" to listOf("lại", "ra", "đi", "về", "tiền", "đồ", "được", "ví"),
            "đưa" to listOf("cho", "ra", "về", "đi", "lên", "xuống", "đón"),
            "mang" to listOf("theo", "lại", "về", "đến", "ra", "đi"),
            "gặp" to listOf("nhau", "lại", "mặt", "gỡ", "bạn", "khó", "may", "phải"),
            "nhìn" to listOf("thấy", "lại", "xem", "nhận", "kỹ", "ra", "nhau", "vào"),
            "hiểu" to listOf("rồi", "không", "biết", "nhầm", "được", "chưa", "ý"),
            "ngồi" to listOf("chơi", "xuống", "làm", "đợi", "chờ", "ăn", "nhà", "im"),
            "đứng" to listOf("dậy", "lên", "đầu", "lại", "đợi", "chờ", "vững", "im"),
            "chạy" to listOf("bộ", "nhanh", "đi", "lại", "xe", "thử", "được"),
            "lái" to listOf("xe", "ô", "máy", "tàu", "buôn"),
            "đặt" to listOf("hàng", "lịch", "bàn", "phòng", "vé", "tên", "mua", "câu"),
            "giao" to listOf("hàng", "tiếp", "thông", "dịch", "lưu", "việc", "diện", "cho"),
            "nhận" to listOf("được", "xét", "thấy", "hàng", "tin", "biết", "định", "ra"),
            "kiểm" to listOf("tra", "soát", "định", "duyệt", "toán"),
            "giải" to listOf("quyết", "thích", "pháp", "trí", "đáp", "thưởng"),
            "quyết" to listOf("định", "tâm", "liệt", "toán"),
            "kế" to listOf("hoạch", "toán", "tiếp", "bên", "thừa"),
            "mục" to listOf("tiêu", "đích", "lục"),
            "báo" to listOf("cáo", "tin", "chí", "lỗi", "hiệu", "động", "trước"),
            "liên" to listOf("hệ", "quan", "tục", "lạc", "kết", "doanh"),
            "hợp" to listOf("tác", "đồng", "lý", "lệ", "nhất", "pháp", "thành"),
            "kinh" to listOf("nghiệm", "doanh", "tế", "ngạc", "điển", "phí"),
            "nghỉ" to listOf("ngơi", "phép", "lễ", "hè", "trưa", "học", "việc"),
            "du" to listOf("lịch", "học", "khách", "thuyền"),
            "thể" to listOf("thao", "hiện", "nào", "dục", "loại", "chất", "lệ"),
            "môi" to listOf("trường", "giới"),
            "xã" to listOf("hội", "giao"),
            "văn" to listOf("hóa", "phòng", "bản", "học", "minh", "nghệ"),
            "giáo" to listOf("dục", "viên", "trình", "sư", "án"),
            "bác" to listOf("sĩ", "học", "ái", "hồ", "ấy", "trai", "gái"),
            "kỹ" to listOf("thuật", "năng", "sư", "lưỡng", "càng"),
            "khoa" to listOf("học", "kỹ", "nội", "ngoại"),
            "phương" to listOf("pháp", "án", "tiện", "hướng", "châm"),
            "chuyên" to listOf("nghiệp", "môn", "gia", "ngành", "đề", "sâu", "dụng"),
            "trực" to listOf("tiếp", "tuyến", "thuộc", "giác"),
            "tổng" to listOf("hợp", "cộng", "thống", "quát", "quan", "kết", "thể", "số"),
            "chi" to listOf("tiết", "phí", "nhánh", "trả", "tiêu"),
            "nước" to listOf("ngoài", "uống", "mắt", "ngọt", "lọc", "biển", "nóng", "ta"),
            "mùa" to listOf("hè", "đông", "xuân", "thu", "mưa", "nắng", "dịch"),
            "trời" to listOf("ơi", "mưa", "nắng", "đất", "lạnh", "nóng", "đẹp", "tối"),
            "cơm" to listOf("trưa", "tối", "sáng", "nhà", "tấm", "chiên", "gà", "rang"),
            "phở" to listOf("bò", "gà", "cuốn", "xào", "trộn", "khô"),
            "bún" to listOf("bò", "chả", "riêu", "đậu", "thịt", "cá", "ốc"),
            "món" to listOf("ăn", "quà", "này", "ngon", "gì", "đồ", "tiền"),
            "nhà" to listOf("hàng", "nước", "trường", "cửa", "máy", "vệ", "xe", "trọ"),
            "phòng" to listOf("ngủ", "khách", "họp", "trọ", "tắm", "làm", "bệnh", "chống"),
            "đường" to listOf("phố", "đi", "sắt", "bộ", "dây", "kính", "link", "truyền"),
            "xe" to listOf("máy", "hơi", "buýt", "đạp", "tải", "ô", "khách", "ôm"),
            "bàn" to listOf("phím", "làm", "ăn", "bạc", "ghế", "giao", "luận", "tay"),
            "màn" to listOf("hình", "ảnh", "chơi"),
            "tin" to listOf("nhắn", "tức", "tưởng", "cậy", "vui", "buồn", "mới"),
            "mai" to listOf("nhé", "đi", "gặp", "làm", "mốt", "sáng"),
            "nay" to listOf("rồi", "mới", "đi", "làm", "có", "trời"),
            "ơi" to listOf("cho", "có", "đang", "đi", "mình", "em", "anh"),
            "ạ" to listOf("em", "anh", "chị", "bạn", "cảm", "vâng"),
            "dạ" to listOf("vâng", "có", "không", "em", "anh", "chị", "cảm", "đúng"),
            "vâng" to listOf("ạ", "anh", "chị", "em", "đúng", "cảm"),
            "ừ" to listOf("nhé", "nha", "đúng", "được", "thôi", "mình", "ok"),
            "ủa" to listOf("sao", "vậy", "thật", "gì", "đâu", "chứ"),
            "hả" to listOf("bạn", "anh", "em", "sao", "gì"),
            "nhỉ" to listOf("bạn", "anh", "em", "sao"),
            "đấy" to listOf("nhé", "nha", "mà", "chứ", "ạ"),
            "thật" to listOf("sự", "ra", "lòng", "không", "tuyệt", "tình", "đáng", "là"),
            "tuyệt" to listOf("vời", "đối", "đẹp", "quá", "tác", "hảo"),
            "màu" to listOf("sắc", "đỏ", "xanh", "trắng", "đen", "vàng", "hồng"),
            "chỗ" to listOf("nào", "này", "đó", "làm", "ở", "ngồi"),
            "cách" to listOf("làm", "nào", "này", "đây", "dùng", "khác", "mạng"),
            "cái" to listOf("gì", "này", "đó", "kia", "nào", "khác", "mới"),
            "việc" to listOf("làm", "này", "đó", "học", "nhà", "gì", "cần"),
            "chuyện" to listOf("gì", "này", "đó", "vui", "buồn", "cũ", "tình"),
            "thứ" to listOf("hai", "ba", "tư", "năm", "sáu", "bảy", "nhất", "tự"),
            "chủ" to listOf("nhật", "yếu", "đề", "động", "tịch", "trì", "nhà", "trương"),
            "ngay" to listOf("lập", "bây", "từ", "khi", "cả", "lúc", "đây", "tức"),
            "lập" to listOf("tức", "trình", "kế", "gia", "luận", "nghiệp"),
            "hoàn" to listOf("thành", "toàn", "hảo", "trả", "cảnh", "thiện"),
            "xuất" to listOf("hiện", "sắc", "phát", "khẩu", "bản", "xứ"),
            "nhập" to listOf("khẩu", "học", "liệu", "mật", "tên", "mã"),
            "tạo" to listOf("ra", "nên", "lập", "điều", "hình", "mới"),
            "xây" to listOf("dựng", "nhà", "đắp"),
            "tổ" to listOf("chức", "quốc", "hợp", "ấm", "tiên", "tông"),
            "nghiên" to listOf("cứu"),
            "phân" to listOf("tích", "biệt", "loại", "phối", "công", "chia"),
            "so" to listOf("sánh", "với"),
            "đánh" to listOf("giá", "bài", "răng", "dấu", "máy", "nhau"),
            "trải" to listOf("nghiệm", "qua"),
            "kỷ" to listOf("niệm", "luật", "lục"),
            "tư" to listOf("vấn", "duy", "cách", "tưởng", "liệu", "nhân"),
            "hỗ" to listOf("trợ"),
            "đảm" to listOf("bảo", "nhận", "đang"),
            "khám" to listOf("phá", "bệnh", "xét", "sức", "thai"),
            "giới" to listOf("thiệu", "hạn", "tính", "trẻ"),
            "thương" to listOf("hiệu", "mại", "yêu", "nhớ", "lượng", "tâm", "nhau", "quá"),
            "chăm" to listOf("sóc", "chỉ", "chú", "lo"),
            "an" to listOf("toàn", "tâm", "ninh", "ủi", "bình", "nhiên", "phận"),
            "ảnh" to listOf("hưởng", "đẹp", "chụp", "cũ", "đại"),
            "nhạc" to listOf("trẻ", "vàng", "sĩ", "nhẹ", "hay", "sống", "cụ"),
            "phim" to listOf("ảnh", "hay", "mới", "bộ", "hành", "hoạt", "hài"),
            "sách" to listOf("vở", "báo", "hay", "mới", "giáo", "truyện"),
            "bài" to listOf("viết", "học", "tập", "hát", "báo", "thi", "toán", "đăng"),
            "lớp" to listOf("học", "trưởng", "một", "trên", "dưới", "trẻ", "người"),
            "đại" to listOf("học", "diện", "biểu", "lý", "gia", "dương", "dịch"),
            "trung" to listOf("tâm", "học", "quốc", "bình", "thực", "gian", "thu"),
            "quốc" to listOf("tế", "gia", "hội", "khánh", "ca"),
            "tinh" to listOf("thần", "tế", "túy", "gọn", "dầu"),
            "tâm" to listOf("lý", "trạng", "sự", "đắc", "huyết", "điểm", "hồn"),
            "hứng" to listOf("thú", "khởi"),
            "ngạc" to listOf("nhiên"),
            "bất" to listOf("ngờ", "kỳ", "cứ", "động", "lợi", "hợp"),
            "hiển" to listOf("thị", "nhiên"),
            "phổ" to listOf("biến", "thông"),
            "truyền" to listOf("thống", "thông", "hình", "tải", "cảm"),
            "cộng" to listOf("đồng", "tác", "hòa", "thêm"),
            "mạng" to listOf("xã", "lưới", "nhện", "yếu", "nhanh", "internet", "chậm", "sống"),
            "trí" to listOf("tuệ", "nhớ", "thức", "tưởng"),
            "dữ" to listOf("liệu", "dội", "tợn"),
            "nền" to listOf("tảng", "kinh", "văn"),
            "hành" to listOf("động", "trình", "vi", "chính", "khách"),
            "phản" to listOf("hồi", "ứng", "ánh", "biện", "đối"),
            "đề" to listOf("xuất", "nghị", "bài", "cập", "thi", "tài"),
            "hướng" to listOf("dẫn", "đi", "tới", "về", "ngoại", "nội"),
            "sẵn" to listOf("sàng", "có"),
            "nhiệt" to listOf("tình", "độ", "huyết", "đới"),
            "thoải" to listOf("mái"),
            "vững" to listOf("chắc", "vàng", "mạnh"),
            "rõ" to listOf("ràng", "hơn", "nhất", "rệt", "không"),
            "đầy" to listOf("đủ", "ắp", "nhà", "rẫy"),
            "nghiêm" to listOf("trọng", "túc", "chỉnh", "khắc", "cấm", "ngặt"),
            "nguy" to listOf("hiểm", "cơ", "kịch", "hại"),
            "may" to listOf("mắn", "mà", "quá", "ra", "rủi", "vá"),
            "đáng" to listOf("yêu", "kể", "tiếc", "nhớ", "chú", "giá"),
            "xứng" to listOf("đáng"),
            "thường" to listOf("xuyên", "ngày", "thấy", "hay", "dùng"),
            "thỉnh" to listOf("thoảng"),
            "đôi" to listOf("khi", "lúc", "bên", "mắt", "tay", "bạn", "giày"),
            "hầu" to listOf("hết", "như"),
            "hoặc" to listOf("là", "không", "có"),
            "hay" to listOf("là", "không", "quá", "lắm", "nhất", "dùng", "ho", "gặp"),
            "tạm" to listOf("biệt", "thời", "ổn", "dừng", "ứng"),
            "tớ" to listOf("không", "đang", "cũng", "muốn", "nghĩ", "đã"),
            "cậu" to listOf("ấy", "bé", "có", "đang", "ơi"),
            "nó" to listOf("không", "có", "là", "đang", "bị", "rất"),
            "ta" to listOf("có", "không", "cần", "nên", "phải", "sẽ"),
            "bố" to listOf("mẹ", "chồng", "vợ", "đẻ", "ơi"),
            "ba" to listOf("mẹ", "má", "người", "năm", "ngày", "tháng"),
            "mẹ" to listOf("ơi", "con", "bố", "chồng", "vợ"),
            "con" to listOf("gái", "trai", "người", "cái", "mèo", "chó", "đường"),
            "vợ" to listOf("chồng", "con", "ơi", "mình"),
            "chồng" to listOf("con", "vợ", "ơi", "mình"),
            "ông" to listOf("bà", "ấy", "nội", "ngoại", "chủ"),
            "bà" to listOf("ấy", "nội", "ngoại", "con", "chủ"),
            "cô" to listOf("ấy", "giáo", "gái", "chú", "đơn"),
            "chú" to listOf("ý", "ấy", "thích", "bác", "trọng"),
            "bé" to listOf("gái", "trai", "con", "nhỏ", "xíu"),
            "ai" to listOf("cũng", "đó", "biết", "mà", "vậy", "nói"),
            "gì" to listOf("đó", "vậy", "nữa", "đâu", "không", "cũng", "thế"),
            "à" to listOf("nhé", "mà", "đúng", "ừ", "vậy"),
            "ôi" to listOf("trời", "giời", "thôi"),
            "phút" to listOf("nữa", "trước", "chốc", "giây", "thôi"),
            "giây" to listOf("phút", "lát", "nữa", "đồng"),
            "nãy" to listOf("giờ", "mới"),
            "hồi" to listOf("xưa", "đó", "nãy", "hộp", "phục", "âm"),
            "lịch" to listOf("trình", "sử", "hẹn", "làm", "sự", "nghỉ"),
            "trưa" to listOf("nay", "mai", "qua", "nắng"),
            "đêm" to listOf("nay", "qua", "khuya", "tối", "trắng"),
            "mưa" to listOf("to", "lớn", "rồi", "phùn", "rào", "gió"),
            "nắng" to listOf("nóng", "đẹp", "gắt", "to", "quá"),
            "gió" to listOf("mát", "lớn", "to", "lạnh", "bão"),
            "tết" to listOf("nguyên", "này", "đến", "âm", "dương"),
            "cửa" to listOf("hàng", "sổ", "chính", "ra", "nhà", "khẩu"),
            "ghế" to listOf("ngồi", "sofa", "da", "gỗ"),
            "giường" to listOf("ngủ", "tủ", "bệnh"),
            "đèn" to listOf("điện", "pin", "đường", "ngủ", "sáng", "đỏ"),
            "quần" to listOf("áo", "bò", "tây", "đùi", "jean"),
            "áo" to listOf("khoác", "phông", "sơ", "dài", "mưa", "thun"),
            "giày" to listOf("dép", "thể", "da", "cao", "lười"),
            "dép" to listOf("lê", "tổ", "xỏ", "đi"),
            "túi" to listOf("xách", "tiền", "đựng", "nilon", "quần"),
            "mũ" to listOf("bảo", "lưỡi", "len", "cối"),
            "kính" to listOf("mắt", "râm", "cận", "chào", "trọng"),
            "chìa" to listOf("khóa"),
            "khóa" to listOf("học", "cửa", "máy", "số", "luận"),
            "vở" to listOf("ghi", "bài", "kịch", "ô"),
            "bút" to listOf("bi", "chì", "máy", "lông", "ký"),
            "giấy" to listOf("tờ", "ăn", "in", "phép", "bạc", "nháp"),
            "thư" to listOf("viện", "giãn", "ký", "mời", "điện"),
            "quà" to listOf("tặng", "sinh", "tết", "cáp", "lưu"),
            "hoa" to listOf("quả", "hồng", "tươi", "đào", "mai", "hậu"),
            "cây" to listOf("xanh", "cối", "cảnh", "xăng", "cầu"),
            "chó" to listOf("mèo", "con", "cảnh", "sói"),
            "mèo" to listOf("con", "cưng", "mun", "mướp"),
            "phố" to listOf("cổ", "đi", "phường", "xá", "lớn"),
            "cầu" to listOf("thủ", "đường", "nguyện", "hôn", "thang", "lông"),
            "sân" to listOf("bay", "vận", "khấu", "bóng", "chơi", "vườn"),
            "bến" to listOf("xe", "tàu", "cảng", "thành", "tre"),
            "tàu" to listOf("hỏa", "điện", "thủy", "bay", "ngầm", "biển"),
            "chuyến" to listOf("đi", "bay", "xe", "tàu", "công", "hàng"),
            "vé" to listOf("máy", "xe", "tàu", "xem", "số", "vào"),
            "tắc" to listOf("đường", "nghẽn", "kè"),
            "kẹt" to listOf("xe", "tiền", "mạng", "cứng"),
            "quận" to listOf("nhất", "huyện", "trung"),
            "tỉnh" to listOf("thành", "táo", "dậy", "lộ"),
            "quê" to listOf("hương", "nhà", "ngoại", "nội", "quán"),
            "biển" to listOf("đảo", "số", "báo", "hiệu", "cả"),
            "núi" to listOf("rừng", "non", "lửa", "cao"),
            "sông" to listOf("hồng", "nước", "ngòi", "biển"),
            "chợ" to listOf("đêm", "tết", "lớn", "trời", "quê"),
            "siêu" to listOf("thị", "nhân", "đẹp", "nhanh", "ngon", "rẻ"),
            "ngân" to listOf("hàng", "sách", "lượng"),
            "bưu" to listOf("điện", "kiện", "cục", "chính"),
            "thái" to listOf("độ", "lan", "bình", "nguyên"),
            "nhật" to listOf("bản", "ký", "tảo"),
            "hàn" to listOf("quốc", "gắn", "huyên"),
            "mỹ" to listOf("phẩm", "thuật", "nhân", "mãn"),
            "mì" to listOf("tôm", "gói", "xào", "cay", "ý", "quảng"),
            "cháo" to listOf("lòng", "gà", "sườn", "vịt", "cá"),
            "lẩu" to listOf("thái", "bò", "gà", "hải", "nấm", "riêu"),
            "thịt" to listOf("bò", "lợn", "heo", "gà", "nướng", "kho", "luộc"),
            "cá" to listOf("nhân", "hồi", "kho", "rán", "chiên", "viên", "cược"),
            "gà" to listOf("rán", "nướng", "luộc", "xào", "tần", "quay"),
            "trứng" to listOf("rán", "luộc", "ốp", "vịt", "gà", "cút"),
            "rau" to listOf("xanh", "củ", "muống", "sống", "sạch", "cải"),
            "canh" to listOf("chua", "cua", "rau", "thịt", "giữ", "bạc"),
            "sữa" to listOf("tươi", "chua", "đặc", "bột", "đậu", "rửa"),
            "kem" to listOf("chống", "đánh", "dưỡng", "tươi", "trộn"),
            "bia" to listOf("hơi", "tươi", "rượu", "lon", "lạnh"),
            "rượu" to listOf("bia", "vang", "trắng", "thuốc"),
            "quán" to listOf("ăn", "cà", "nhậu", "nước", "quen", "phở"),
            "ngon" to listOf("quá", "lắm", "miệng", "nhất", "bổ", "lành"),
            "nóng" to listOf("quá", "lắm", "lạnh", "bức", "nảy", "hổi"),
            "lạnh" to listOf("quá", "lắm", "lẽo", "lùng", "buốt", "ngắt"),
            "ngọt" to listOf("ngào", "quá", "lắm", "thanh"),
            "cay" to listOf("quá", "nồng", "đắng", "lắm"),
            "đói" to listOf("bụng", "quá", "lắm", "rồi", "khát"),
            "thuốc" to listOf("lá", "men", "uống", "bổ", "nam", "tây", "nhỏ"),
            "y" to listOf("tế", "tá", "học", "khoa", "như", "nguyên"),
            "đau" to listOf("đầu", "bụng", "lưng", "họng", "lòng", "nhức", "quá"),
            "mệt" to listOf("mỏi", "quá", "lắm", "rồi"),
            "ốm" to listOf("rồi", "đau", "quá", "yếu"),
            "sốt" to listOf("cao", "nhẹ", "rồi", "ruột", "cà"),
            "tay" to listOf("chân", "nghe", "trái", "phải", "lái", "nghề"),
            "chân" to listOf("thành", "thật", "tay", "dung", "lý"),
            "mắt" to listOf("kính", "sáng", "đẹp", "mờ", "cá"),
            "mặt" to listOf("trời", "hàng", "bằng", "tiền", "nạ", "mũi"),
            "tóc" to listOf("dài", "ngắn", "đẹp", "tai", "bạc"),
            "tim" to listOf("mạch", "thai", "đập"),
            "máu" to listOf("nóng", "lạnh", "me", "mủ"),
            "điểm" to listOf("số", "cao", "đến", "danh", "mạnh", "yếu"),
            "bằng" to listOf("cấp", "lái", "chứng", "nhau", "hữu", "lòng"),
            "trang" to listOf("web", "chủ", "bị", "trí", "sức", "phục"),
            "bản" to listOf("thân", "đồ", "tin", "nhạc", "quyền", "vẽ", "chất"),
            "phiên" to listOf("bản", "dịch", "họp", "tòa"),
            "tính" to listOf("năng", "toán", "cách", "chất", "tiền", "giá"),
            "chức" to listOf("năng", "vụ", "quyền", "danh"),
            "cài" to listOf("đặt", "lại", "máy", "ứng"),
            "thiết" to listOf("kế", "bị", "lập", "yếu", "thực"),
            "mã" to listOf("số", "hóa", "vạch", "giảm", "nguồn"),
            "lỗi" to listOf("rồi", "hệ", "mạng", "kỹ", "nhỏ", "lầm"),
            "dự" to listOf("án", "báo", "kiến", "định", "tiệc", "phòng"),
            "họp" to listOf("mặt", "báo", "nhóm", "hành", "online"),
            "lương" to listOf("thưởng", "cao", "tháng", "tâm", "thực"),
            "thị" to listOf("trường", "xã", "giác", "tộc"),
            "cầm" to listOf("tay", "lấy", "theo", "đồ"),
            "bỏ" to listOf("qua", "đi", "lại", "rơi", "cuộc", "ra"),
            "giữ" to listOf("gìn", "lại", "nguyên", "cho", "sức", "chỗ"),
            "mở" to listOf("cửa", "ra", "rộng", "máy", "lên", "đầu"),
            "đóng" to listOf("cửa", "góp", "lại", "băng", "tiền", "vai"),
            "bật" to listOf("đèn", "lên", "máy", "nhạc", "cười"),
            "tắt" to listOf("đèn", "máy", "đi", "nguồn"),
            "viết" to listOf("bài", "thư", "ra", "lại", "tiếp", "code"),
            "đọc" to listOf("sách", "báo", "lại", "xong", "hiểu", "tin"),
            "hỏi" to listOf("thăm", "lại", "xem", "chút", "thử", "ý"),
            "kể" to listOf("chuyện", "lại", "cả", "ra", "từ"),
            "nằm" to listOf("ngủ", "xuống", "nghỉ", "mơ", "trong"),
            "dậy" to listOf("sớm", "chưa", "rồi", "đi", "muộn"),
            "tắm" to listOf("rửa", "nắng", "biển", "xong"),
            "rửa" to listOf("tay", "mặt", "bát", "chén", "xe"),
            "nấu" to listOf("ăn", "cơm", "nước", "canh"),
            "dọn" to listOf("dẹp", "nhà", "phòng", "đồ"),
            "giặt" to listOf("đồ", "quần", "giày"),
            "sửa" to listOf("chữa", "lại", "xe", "lỗi", "nhà", "đổi"),
            "trồng" to listOf("cây", "hoa", "rau"),
            "chụp" to listOf("ảnh", "hình", "màn"),
            "quay" to listOf("lại", "phim", "video", "về", "đầu"),
            "cười" to listOf("nói", "tươi", "lớn", "đùa", "xòa"),
            "khóc" to listOf("lóc", "nhè", "thầm", "rồi"),
            "hát" to listOf("hay", "nhạc", "hò", "karaoke"),
            "vẽ" to listOf("tranh", "hình", "đẹp"),
            "tập" to listOf("thể", "trung", "luyện", "đoàn", "hợp", "gym"),
            "hẹn" to listOf("gặp", "hò", "lại", "nhau", "giờ"),
            "mời" to listOf("bạn", "anh", "chị", "em", "vào", "ăn"),
            "đón" to listOf("nhận", "chờ", "xem", "tết", "khách", "con"),
            "thăm" to listOf("hỏi", "quan", "nhà", "bệnh"),
            "tặng" to listOf("quà", "cho", "bạn", "em", "anh"),
            "chuyển" to listOf("khoản", "đổi", "sang", "tiền", "hàng", "đi"),
            "kiếm" to listOf("tiền", "việc", "ra", "được"),
            "tiết" to listOf("kiệm", "lộ", "mục", "trời"),
            "tốn" to listOf("kém", "thời", "tiền", "công"),
            "mong" to listOf("muốn", "đợi", "chờ", "rằng", "được", "bạn"),
            "hy" to listOf("vọng", "sinh"),
            "ước" to listOf("mơ", "gì", "muốn", "lượng", "tính"),
            "sợ" to listOf("hãi", "quá", "lắm", "rằng", "không", "bị"),
            "lo" to listOf("lắng", "ngại", "âu", "cho", "liệu", "gì"),
            "giận" to listOf("dữ", "rồi", "nhau", "hờn"),
            "ghét" to listOf("quá", "nhất", "bỏ"),
            "ngại" to listOf("quá", "ngùng", "gì"),
            "tiếc" to listOf("quá", "nuối", "thương", "lắm"),
            "quen" to listOf("thuộc", "biết", "nhau", "rồi", "mắt"),
            "trên" to listOf("đây", "mạng", "trời", "thế", "dưới", "đường"),
            "dưới" to listOf("đây", "đất", "nước", "nhà", "này"),
            "bên" to listOf("cạnh", "trong", "ngoài", "trên", "dưới", "kia", "này"),
            "cạnh" to listOf("tranh", "nhau", "bên", "đó"),
            "mỗi" to listOf("ngày", "người", "lần", "năm", "tháng", "tuần"),
            "chiếc" to listOf("xe", "áo", "lá", "nhẫn", "máy"),
            "quyển" to listOf("sách", "vở", "truyện"),
            "cuốn" to listOf("sách", "hút", "truyện", "phim"),
            "bức" to listOf("ảnh", "tranh", "thư", "tường", "xúc"),
            "căn" to listOf("nhà", "hộ", "phòng", "bản", "cứ"),
            "bộ" to listOf("phim", "đồ", "phận", "máy", "sưu", "luật"),
            "bát" to listOf("phở", "cơm", "bún", "canh", "cháo"),
            "tô" to listOf("phở", "bún", "mì", "canh", "màu"),
            "ly" to listOf("cà", "trà", "nước", "bia", "hôn"),
            "nhiêu" to listOf("tiền", "người", "tuổi", "đây"),
            "thêm" to listOf("một", "vào", "nữa", "nhiều", "chút", "thông"),
            "bớt" to listOf("đi", "lại", "chút", "đau", "mệt"),
            "hơn" to listOf("nữa", "nhiều", "hết", "cả", "nhau", "rất"),
            "càng" to listOf("ngày", "nhiều", "tốt", "lúc", "cao", "lớn"),
            "nhất" to listOf("là", "định", "trí", "thế", "quán"),
            "lắm" to listOf("rồi", "nhé", "luôn", "nha", "đó"),
            "cực" to listOf("kỳ", "đẹp", "hay", "mạnh", "khổ"),
            "khá" to listOf("nhiều", "tốt", "hay", "đẹp", "lâu", "ổn"),
            "chẳng" to listOf("có", "biết", "sao", "phải", "thể", "ai"),
            "chả" to listOf("có", "biết", "sao", "phải", "lụa", "giò"),
            "nữa" to listOf("không", "nhé", "nha", "rồi", "đâu", "chứ"),
            "nhau" to listOf("nhé", "đi", "rồi", "mãi", "nữa"),
            "sai" to listOf("lầm", "rồi", "sót", "lệch", "chính"),
            "cũ" to listOf("kỹ", "rồi", "hơn", "kĩ"),
            "cao" to listOf("cấp", "hơn", "nhất", "quá", "đẳng", "tốc"),
            "thấp" to listOf("hơn", "nhất", "quá", "thoáng"),
            "dài" to listOf("hơn", "hạn", "nhất", "quá", "dòng"),
            "ngắn" to listOf("gọn", "hạn", "hơn", "nhất", "ngủi"),
            "rộng" to listOf("rãi", "lớn", "hơn", "nhất"),
            "sâu" to listOf("sắc", "rộng", "xa", "hơn"),
            "nặng" to listOf("nề", "quá", "hơn", "nhất"),
            "nhẹ" to listOf("nhàng", "nhõm", "hơn", "quá"),
            "sạch" to listOf("sẽ", "đẹp", "bóng"),
            "mạnh" to listOf("mẽ", "hơn", "nhất", "khỏe", "tay"),
            "yếu" to listOf("tố", "đuối", "ớt", "hơn", "kém"),
            "giỏi" to listOf("giang", "quá", "nhất", "hơn", "lắm"),
            "xấu" to listOf("hổ", "xí", "quá", "đi", "tính"),
            "trẻ" to listOf("em", "trung", "tuổi", "con", "hơn"),
            "xa" to listOf("xôi", "cách", "nhau", "quá", "nhà", "hơn"),
            "gần" to listOf("đây", "gũi", "nhất", "nhà", "như", "nhau"),
            "sớm" to listOf("nhất", "hơn", "mai", "quá", "thôi"),
            "muộn" to listOf("rồi", "màng", "quá", "hơn", "nhất"),
            "thiếu" to listOf("sót", "nhi", "nữ", "gì", "tiền"),
            "đủ" to listOf("rồi", "dùng", "sức", "tiền", "điều"),
            "khẩn" to listOf("cấp", "trương"),
            "ổn" to listOf("định", "rồi", "không", "chưa", "áp"),
            "phù" to listOf("hợp"),
            "cụ" to listOf("thể", "ông", "bà"),
            "phụ" to listOf("nữ", "thuộc", "huynh", "kiện", "trách", "tùng"),
            "lạ" to listOf("lùng", "quá", "nhỉ", "mặt", "thường"),
        )
    }
}
