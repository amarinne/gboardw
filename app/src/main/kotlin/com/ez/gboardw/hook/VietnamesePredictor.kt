package com.ez.gboardw.hook

import com.ez.gboardw.engine.NativeEngine
import java.io.File
import java.util.Locale

internal data class SuggestionItem(
    val text: String,
    val isNextWord: Boolean,
    val isPrimary: Boolean = false,
)

/**
 * Tap-only Laban-style Vietnamese suggestion engine:
 * - Mid-word: frequency-ranked diacritic/tone variants + prefix completions from Vikey's
 *   pinned Vietnamese syllable table, boosted by previous-word compound/bigram context.
 * - Post-space: Vietnamese compound and next-word predictions from curated everyday pairs
 *   plus lightweight on-device user-bigram learning.
 */
internal class VietnamesePredictor(private val storageFile: File? = null) {
    private val userBigrams = LinkedHashMap<String, LinkedHashMap<String, Int>>()
    private var dirtyCount = 0

    init {
        loadUserBigrams()
    }

    fun suggest(currentWord: String, prevWord: String, maxResults: Int = 6): List<SuggestionItem> {
        if (maxResults <= 0) return emptyList()
        val prevLower = prevWord.trim().lowercase(VI_LOCALE)
        if (currentWord.isEmpty()) {
            if (prevLower.isEmpty()) return emptyList()
            return nextWords(prevLower, maxResults).mapIndexed { idx, w ->
                SuggestionItem(w, isNextWord = true, isPrimary = idx == 0)
            }
        }
        val nativeCandidates = runCatching { NativeEngine.suggest(currentWord, maxResults * 2) }
            .getOrDefault(emptyArray())
        if (nativeCandidates.isEmpty()) return emptyList()

        val nextForPrev = if (prevLower.isNotEmpty()) nextWordRankMap(prevLower) else emptyMap()
        val lowerCurrent = currentWord.lowercase(VI_LOCALE)

        // Re-rank with bigram context boost while preserving exact typed word visibility.
        val ranked = nativeCandidates.mapIndexed { idx, cand ->
            val baseRank = (nativeCandidates.size - idx) * 10
            val bigramBoost = nextForPrev[cand] ?: 0
            cand to (baseRank + bigramBoost)
        }.sortedByDescending { it.second }
            .map { matchCase(it.first, currentWord) }
            .distinct()
            .take(maxResults)

        // If user typed a valid word and it wasn't ranked first, keep top prediction primary.
        return ranked.mapIndexed { idx, word ->
            val primary = idx == 0 && word.lowercase(VI_LOCALE) != lowerCurrent
            SuggestionItem(word, isNextWord = false, isPrimary = primary)
        }
    }

    fun recordPair(prevWord: String, word: String) {
        val prev = prevWord.trim().lowercase(VI_LOCALE)
        val next = word.trim().lowercase(VI_LOCALE)
        if (prev.length !in 1..20 || next.length !in 1..20) return
        if (!prev.any(Char::isLetter) || !next.any(Char::isLetter)) return
        synchronized(userBigrams) {
            val map = userBigrams.getOrPut(prev) { LinkedHashMap() }
            map[next] = (map[next] ?: 0) + 1
            if (map.size > MAX_NEXT_PER_WORD) {
                val weakest = map.entries.minByOrNull { it.value }?.key
                if (weakest != null) map.remove(weakest)
            }
            if (userBigrams.size > MAX_USER_KEYS) {
                val oldest = userBigrams.keys.firstOrNull()
                if (oldest != null) userBigrams.remove(oldest)
            }
            if (++dirtyCount >= 8) {
                dirtyCount = 0
                val snapshot = snapshotBigramsLocked()
                writeAsync(snapshot)
            }
        }
    }

    fun flush() {
        val snapshot = synchronized(userBigrams) {
            if (dirtyCount <= 0) return
            dirtyCount = 0
            snapshotBigramsLocked()
        }
        writeSnapshot(snapshot)
    }

    fun flushAsync() {
        val snapshot = synchronized(userBigrams) {
            if (dirtyCount <= 0) return
            dirtyCount = 0
            snapshotBigramsLocked()
        }
        writeAsync(snapshot)
    }

    private fun nextWordRankMap(prevLower: String): Map<String, Int> {
        val scores = HashMap<String, Int>()
        CURATED_NEXT[prevLower]?.forEachIndexed { idx, w ->
            scores[w] = 120 - idx * 12
        }
        synchronized(userBigrams) {
            userBigrams[prevLower]?.forEach { (w, count) ->
                val bonus = 80 + minOf(count, 20) * 8
                scores[w] = maxOf(scores[w] ?: 0, bonus)
            }
        }
        return scores
    }

    private fun nextWords(prevLower: String, maxResults: Int): List<String> {
        val scores = LinkedHashMap<String, Int>()
        synchronized(userBigrams) {
            userBigrams[prevLower]?.entries
                ?.sortedByDescending { it.value }
                ?.forEach { (w, count) -> scores[w] = 200 + minOf(count, 30) * 10 }
        }
        CURATED_NEXT[prevLower]?.forEachIndexed { idx, w ->
            val cur = 150 - idx * 10
            scores[w] = maxOf(scores[w] ?: 0, cur)
        }
        if (scores.isEmpty()) return emptyList()
        return scores.entries
            .sortedByDescending { it.value }
            .take(maxResults)
            .map { formatNextWord(prevLower, it.key) }
    }

    private fun formatNextWord(prevLower: String, next: String): String =
        if (prevLower == "việt" && next == "nam") "Nam"
        else if (prevLower == "hà" && next == "nội") "Nội"
        else if (prevLower == "hồ" && next == "chí") "Chí"
        else if (prevLower == "chí" && next == "minh") "Minh"
        else if (prevLower == "sài" && next == "gòn") "Gòn"
        else if (prevLower == "đà" && next == "nẵng") "Nẵng"
        else next

    private fun loadUserBigrams() {
        val file = storageFile ?: return
        if (!file.isFile || file.length() > 131_072) return
        runCatching {
            file.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val parts = line.split('\t')
                    if (parts.size == 3) {
                        val count = parts[2].toIntOrNull() ?: return@forEach
                        if (count > 0) {
                            val map = userBigrams.getOrPut(parts[0]) { LinkedHashMap() }
                            map[parts[1]] = count
                        }
                    }
                }
            }
        }
    }

    private val ioLock = Any()

    private fun snapshotBigramsLocked(): List<String> {
        val lines = ArrayList<String>()
        userBigrams.forEach { (prev, nexts) ->
            nexts.forEach { (next, count) ->
                lines.add("$prev\t$next\t$count")
            }
        }
        return lines
    }

    private fun writeAsync(lines: List<String>) {
        if (storageFile == null) return
        Thread({ writeSnapshot(lines) }, "GboardWBigramSave").apply { isDaemon = true }.start()
    }

    private fun writeSnapshot(lines: List<String>) {
        val file = storageFile ?: return
        synchronized(ioLock) {
            runCatching {
                file.parentFile?.mkdirs()
                val temp = File(file.parentFile, file.name + ".new")
                temp.bufferedWriter().use { out ->
                    lines.forEach { line ->
                        out.write(line)
                        out.newLine()
                    }
                }
                if (!temp.renameTo(file)) {
                    temp.copyTo(file, overwrite = true)
                    temp.delete()
                }
            }
        }
    }

    companion object {
        private val VI_LOCALE = Locale.forLanguageTag("vi")
        private const val MAX_USER_KEYS = 400
        private const val MAX_NEXT_PER_WORD = 8

        internal fun matchCase(candidate: String, typed: String): String {
            if (typed.isEmpty() || candidate.isEmpty()) return candidate
            val letters = typed.filter(Char::isLetter)
            if (letters.isEmpty()) return candidate
            if (letters.length >= 2 && letters.all(Char::isUpperCase)) {
                return candidate.uppercase(VI_LOCALE)
            }
            if (Character.isUpperCase(typed[0])) {
                return candidate.substring(0, 1).uppercase(VI_LOCALE) + candidate.substring(1)
            }
            return candidate
        }

        // Compact curated Vietnamese compound-word & conversational next-word table.
        private val CURATED_NEXT: Map<String, List<String>> = mapOf(
            "việt" to listOf("nam", "ngữ", "hóa", "kiều"),
            "tiếng" to listOf("việt", "anh", "nói", "cười", "ồn", "gọi"),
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
            "anh" to listOf("em", "ấy", "ơi", "chị", "có", "đang", "hùng"),
            "em" to listOf("ơi", "bé", "ấy", "có", "đang", "không", "nhé"),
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
            "bình" to listOf("thường", "an", "yên", "luận", "tĩnh", "chọn", "đẳng"),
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
            "luôn" to listOf("luôn", "có", "được", "là", "nhớ"),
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
            "cần" to listOf("thiết", "phải", "có", "làm", "gì", "giúp"),
            "phải" to listOf("không", "làm", "có", "đi", "biết", "chăng"),
            "hết" to listOf("rồi", "sức", "mình", "hạn", "thảy"),
            "xong" to listOf("rồi", "chưa", "việc", "xuôi"),
            "đúng" to listOf("rồi", "không", "là", "đắn", "giờ", "hạn"),
            "ok" to listOf("bạn", "nhé", "luôn", "rồi", "anh", "em"),
            "nhé" to listOf("bạn", "anh", "em", "mọi"),
            "nha" to listOf("bạn", "anh", "em", "trang"),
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
            "luôn" to listOf("nhé", "nha", "đi", "rồi", "có"),
        )
    }
}
