package com.yinsu.app.ui.search

import kotlin.math.abs

/**
 * Smart album tags. `aliases` power text search; English ML Kit labels drive on-device
 * classification. Enum order is the order sections appear in the search page.
 */
internal enum class PhotoTag(val label: String, val aliases: Set<String> = emptySet()) {
    Scenery("风景", setOf("风景", "山", "湖", "海", "大海", "高山", "天空", "日落", "晚霞", "海边")),
    Animal("动物", setOf("动物", "猫", "小猫", "猫咪", "狗", "小狗", "狗狗", "宠物", "鸟")),
    Children("儿童", setOf("儿童", "宝宝", "娃娃", "小孩", "孩子")),
    Study("学习", setOf("学习", "笔记", "作业", "课件", "书籍", "黑板", "试卷")),
    Transport("交通", setOf("交通", "汽车", "火车", "飞机", "高铁", "自行车", "摩托车")),
    Document("证件", setOf("证件", "身份证", "护照", "卡证", "驾驶证", "发票", "合同")),
    Selfie("自拍", setOf("自拍")),
    Food("美食", setOf("美食", "食物", "火锅", "烧烤", "咖啡", "蛋糕", "水果", "甜品", "聚餐")),
    Digital("数码", setOf("数码", "电脑", "手机", "相机", "平板", "耳机")),
    Group("合影", setOf("合影", "合照", "聚会")),
    Plant("植物", setOf("植物", "花", "花朵", "树", "树木", "绿植")),
    Screenshot("截图", setOf("截图", "截屏", "屏幕截图", "screenshot", "screenshots"));

    companion object {
        private val colorOsScreenshot = Regex("""^S\d{5,6}-\d{6}(?:\D.*)?$""", RegexOption.IGNORE_CASE)

        fun match(name: String, folder: String?): PhotoTag? {
            if (colorOsScreenshot.matches(name.trim())) return Screenshot
            return entries.firstOrNull { tag ->
                if (tag in contentOnlyTags) return@firstOrNull false
                val hit: (String) -> Boolean = { text ->
                    tag.aliases.any { alias ->
                        if (alias.length == 1) false else text.contains(alias, ignoreCase = true)
                    }
                }
                hit(name) || folder?.let(hit) ?: false
            }
        }
    }
}

internal data class ScoredLabel(val text: String, val confidence: Float)

internal data class DetectedFaceSummary(
    val width: Int,
    val height: Int,
    val yawDeg: Float,
    val pitchDeg: Float,
)

private val strongSceneryKeywords = listOf(
    "nature", "landscape", "mountain", "sea", "ocean", "beach", "coast", "sunset", "sunrise",
    "lake", "river", "waterfall", "desert", "grassland", "glacier", "canyon", "valley", "horizon", "forest",
)
private val weakSceneryKeywords = listOf("sky", "cloud", "snow")

private val specificAnimalKeywords = listOf(
    "cat", "dog", "bird", "fish", "rabbit", "horse", "insect", "butterfly", "panda", "penguin", "feline", "canine",
)
private val genericAnimalKeywords = listOf("animal", "pet", "wildlife", "mammal")

private val strongPlantKeywords = listOf("plant", "flower", "blossom", "garden", "houseplant", "bouquet", "petal")
private val weakPlantKeywords = listOf("tree", "leaf", "grass")

// Roads, traffic and restaurants are context, not evidence that the category is the subject.
private val specificTransportKeywords = listOf(
    "car", "automobile", "train", "bus", "truck", "airplane", "aircraft", "airliner", "helicopter",
    "bicycle", "motorcycle", "boat", "ship", "subway", "scooter", "van", "ferry", "tram", "taxi",
)
private val genericTransportKeywords = listOf("vehicle")

private val specificFoodKeywords = listOf(
    "dessert", "fruit", "vegetable", "cake", "bread", "baked goods", "coffee", "tea", "soup", "salad",
    "pizza", "sushi", "noodle", "meat", "seafood", "ice cream", "barbecue",
)
private val genericFoodKeywords = listOf("food", "dish", "cuisine", "meal", "snack", "drink", "beverage", "fast food")

// A filename or album name cannot establish the visual subject in these categories.
private val contentOnlyTags = setOf(PhotoTag.Animal, PhotoTag.Transport, PhotoTag.Food, PhotoTag.Plant)

private val labelKeywords: Map<PhotoTag, List<String>> = mapOf(
    PhotoTag.Scenery to (strongSceneryKeywords + weakSceneryKeywords),
    PhotoTag.Animal to (specificAnimalKeywords + genericAnimalKeywords),
    PhotoTag.Children to listOf("child", "kid", "baby", "toddler", "infant"),
    PhotoTag.Study to listOf("book", "textbook", "notebook", "pen", "pencil", "stationery", "blackboard", "whiteboard", "exam", "homework", "handwriting", "classroom", "publication", "reading"),
    PhotoTag.Transport to (specificTransportKeywords + genericTransportKeywords),
    PhotoTag.Document to listOf("document", "passport", "identity", "certificate", "license", "diploma", "contract", "receipt", "id card"),
    PhotoTag.Food to (specificFoodKeywords + genericFoodKeywords),
    PhotoTag.Digital to listOf("electronics", "computer", "laptop", "mobile phone", "smartphone", "camera", "keyboard", "monitor", "headphones", "tablet", "television", "gadget"),
    PhotoTag.Plant to (strongPlantKeywords + weakPlantKeywords),
)

private val personKeywords = listOf("person", "people", "face", "portrait", "selfie", "girl", "boy", "man", "woman", "child", "baby", "smile", "crowd")

/** Maps ML Kit label texts to tags with word boundaries, so "carrot" never hits "car". */
internal fun photoTagsFromLabels(labels: List<String>): Set<PhotoTag> = buildSet {
    for (raw in labels) {
        for ((tag, keywords) in labelKeywords) {
            if (keywords.any { matchKeyword(raw, it) }) add(tag)
        }
    }
}

/**
 * Detects phone screen captures (including ADB `screencap` PNGs without "Screenshot" in the filename)
 * while never flagging real camera photos (which carry EXIF MAKE/MODEL or standard 4:3/3:2 ratios).
 */
internal fun isScreenCapture(
    name: String,
    width: Int,
    height: Int,
    hasCameraExif: Boolean,
    screenW: Int = 0,
    screenH: Int = 0,
): Boolean {
    if (hasCameraExif || width <= 0 || height <= 0) return false
    if (screenW > 0 && screenH > 0) {
        if ((width == screenW && height == screenH) || (width == screenH && height == screenW)) return true
    }
    val isPng = name.endsWith(".png", ignoreCase = true)
    if (!isPng) return false
    val minSide = minOf(width, height)
    val maxSide = maxOf(width, height)
    if (minSide < 720) return false
    val aspect = maxSide.toFloat() / minSide.toFloat()
    return aspect in 1.75f..2.50f
}

/**
 * Classifies one photo using scored ML Kit labels, detected face geometry, and metadata rules.
 * Applies per-category confidence bars and suppresses background noise on portraits/screenshots.
 */
internal fun classifyPhotoContent(
    labels: List<ScoredLabel>,
    faces: List<DetectedFaceSummary>,
    imgWidth: Int,
    imgHeight: Int,
    isFrontCamera: Boolean = false,
    ruleTag: PhotoTag? = null,
    hasCameraExif: Boolean = false,
    screenCaptureHint: Boolean = false,
): Set<PhotoTag> = buildSet {
    val mlScreenshot = !hasCameraExif && labels.any { it.confidence >= 0.72f && matchKeyword(it.text, "screenshot") }
    val isScreenshot = ruleTag == PhotoTag.Screenshot || screenCaptureHint || mlScreenshot
    if (isScreenshot) {
        add(PhotoTag.Screenshot)
        return@buildSet
    }
    ruleTag?.takeUnless { it in contentOnlyTags }?.let { add(it) }

    val imgArea = (imgWidth.toFloat() * imgHeight.toFloat()).coerceAtLeast(1f)
    val significantFaces = faces.filter { f ->
        imgWidth > 0 && imgHeight > 0 &&
            (f.width >= imgWidth * 0.05f || f.height >= imgHeight * 0.05f)
    }.sortedByDescending { it.width * it.height }
    // Labels can identify a human subject even when the face is turned away or missed.
    val hasHumanSubject = significantFaces.isNotEmpty() || labels.any {
        it.confidence >= 0.75f && isPersonLabel(it.text)
    }
    val largestFace = significantFaces.firstOrNull()
    val largestFaceAreaRatio = largestFace?.let { (it.width.toFloat() * it.height.toFloat()) / imgArea } ?: 0f
    val specificSubjectBar = if (hasHumanSubject) 0.92f else 0.80f

    var sceneryHit = false
    var plantHit = false
    var specificAnimalConfidence = 0f
    var genericAnimalConfidence = 0f

    for (item in labels) {
        val text = item.text
        val conf = item.confidence
        if (conf < 0.60f) continue

        if (conf >= 0.65f) {
            if (labelKeywords.getValue(PhotoTag.Scenery).any { matchKeyword(text, it) }) sceneryHit = true
            if (!hasHumanSubject && labelKeywords.getValue(PhotoTag.Plant).any { matchKeyword(text, it) }) {
                plantHit = true
            }
        }

        // Treat a label as either species evidence or generic support, never both.
        if (specificAnimalKeywords.any { matchKeyword(text, it) }) {
            specificAnimalConfidence = maxOf(specificAnimalConfidence, conf)
        } else if (genericAnimalKeywords.any { matchKeyword(text, it) }) {
            genericAnimalConfidence = maxOf(genericAnimalConfidence, conf)
        }

        if (conf >= 0.68f && labelKeywords.getValue(PhotoTag.Children).any { matchKeyword(text, it) }) {
            add(PhotoTag.Children)
        }
        if (conf >= 0.62f && labelKeywords.getValue(PhotoTag.Study).any { matchKeyword(text, it) }) {
            add(PhotoTag.Study)
        }
        if ((conf >= specificSubjectBar && specificTransportKeywords.any { matchKeyword(text, it) }) ||
            (!hasHumanSubject && conf >= 0.85f && genericTransportKeywords.any { matchKeyword(text, it) })
        ) {
            add(PhotoTag.Transport)
        }
        if (conf >= 0.65f && labelKeywords.getValue(PhotoTag.Document).any { matchKeyword(text, it) }) {
            add(PhotoTag.Document)
        }
        if ((conf >= specificSubjectBar && specificFoodKeywords.any { matchKeyword(text, it) }) ||
            (!hasHumanSubject && conf >= 0.85f && genericFoodKeywords.any { matchKeyword(text, it) })
        ) {
            add(PhotoTag.Food)
        }
        if (conf >= 0.68f && labelKeywords.getValue(PhotoTag.Digital).any { matchKeyword(text, it) }) {
            add(PhotoTag.Digital)
        }
    }

    // 风景 means the scenery is the subject: any person in the frame disqualifies the photo.
    if (faces.isEmpty() && sceneryHit) add(PhotoTag.Scenery)
    if (plantHit) add(PhotoTag.Plant)

    // In portraits, even high generic labels can describe a backdrop or misread hair/clothing.
    val hasAnimalSubject = if (hasHumanSubject) {
        specificAnimalConfidence >= 0.95f ||
            (specificAnimalConfidence >= 0.90f && genericAnimalConfidence >= 0.86f)
    } else {
        specificAnimalConfidence >= 0.80f || genericAnimalConfidence >= 0.84f
    }
    if (hasAnimalSubject) add(PhotoTag.Animal)

    if (significantFaces.size >= 2) {
        val largestW = significantFaces[0].width.toFloat().coerceAtLeast(1f)
        val secondW = significantFaces[1].width.toFloat()
        if (secondW / largestW >= 0.35f) add(PhotoTag.Group)
    } else if (significantFaces.size == 1 && largestFace != null) {
        val widthRatio = largestFace.width.toFloat() / imgWidth.coerceAtLeast(1)
        val mlSelfie = labels.any { it.confidence >= 0.55f && matchKeyword(it.text, "selfie") }
        val closeFrontal = (widthRatio >= 0.22f || largestFaceAreaRatio >= 0.055f) &&
            abs(largestFace.yawDeg) <= 28f && abs(largestFace.pitchDeg) <= 25f
        if (isFrontCamera || mlSelfie || closeFrontal) {
            add(PhotoTag.Selfie)
        }
    }
}

/** Labels that hint at people; retained for compatibility and tests. */
internal fun isPersonLabel(label: String): Boolean = personKeywords.any { matchKeyword(label, it) }

/** Animal labels are the most confusion-prone (fur ≈ hair), so they get a stricter bar. */
internal fun isAnimalLabel(label: String): Boolean = (labelKeywords[PhotoTag.Animal] ?: emptyList()).any { matchKeyword(label, it) }

/**
 * Matches a search query against an album title or its aliases with whitespace stripping,
 * common suffix normalization ("市"/"省"/"年"), and substring matching.
 */
internal fun matchesAlbumQuery(query: String, title: String, aliases: Set<String>): Boolean {
    val q = normalizeSearchToken(query)
    if (q.isEmpty()) return false
    val normTitle = normalizeSearchToken(title)
    if (normTitle == q || normTitle.contains(q)) return true
    for (rawAlias in aliases) {
        val alias = normalizeSearchToken(rawAlias)
        if (alias.isEmpty()) continue
        if (alias == q || alias.contains(q)) return true
        if (alias.length >= 2 && q.contains(alias)) return true
    }
    return false
}

private fun normalizeSearchToken(raw: String): String {
    val compact = raw.filterNot(Char::isWhitespace).lowercase()
    return when {
        compact.length > 2 && compact.endsWith("自治区") -> compact.dropLast(3)
        compact.length > 1 && (compact.endsWith("市") || compact.endsWith("省") || compact.endsWith("年")) -> compact.dropLast(1)
        else -> compact
    }
}

internal fun matchKeyword(text: String, keyword: String): Boolean {
    val label = text.trim().lowercase()
    if (label.isEmpty()) return false
    var idx = label.indexOf(keyword)
    while (idx >= 0) {
        val before = if (idx == 0) ' ' else label[idx - 1]
        val after = label.getOrNull(idx + keyword.length) ?: ' '
        if (!before.isLetter() && !after.isLetterOrDigit()) return true
        idx = label.indexOf(keyword, idx + 1)
    }
    return false
}

internal fun classifyPhoto(name: String, folder: String?): PhotoTag? = PhotoTag.match(name, folder)

private val nonHumanSubjectKeywords = listOf(
    "sculpture", "statue", "figurine", "doll", "toy", "plush", "stuffed toy", "teddy",
    "cartoon", "anime", "comics", "clock", "watch", "poster", "painting", "drawing",
    "illustration", "mannequin", "action figure", "artifact", "museum", "pottery",
    "ceramic", "mask", "puppet", "monument", "carving", "bust", "art", "artwork",
    "sketch", "fresco", "mural", "relief", "bronze", "marble", "antique", "terracotta",
    "porcelain", "vase", "jug", "pitcher", "tableware", "earthenware", "archaeology",
)

private val humanSubjectKeywords = listOf(
    "person", "people", "selfie", "smile", "smiling", "child", "baby", "toddler",
    "crowd", "portrait", "family", "team", "wedding", "bride", "groom", "boy",
    "girl", "man", "woman", "human", "hair", "eyelash", "flesh",
)

/**
 * True when any label strongly points at an inanimate face-like subject (statue, doll, cartoon,
 * poster...). Independent of whether people are also present, so callers can decide to inspect
 * individual face crops in mixed photos (people + statue) instead of dropping the whole photo.
 */
internal fun hasNonHumanHint(labels: List<ScoredLabel>): Boolean =
    labels.any { scored ->
        scored.confidence >= 0.65f && nonHumanSubjectKeywords.any { matchKeyword(scored.text, it) }
    }

private val humanIdentityKeywords = listOf(
    "person", "people", "selfie", "child", "baby", "toddler", "crowd",
    "family", "team", "wedding", "bride", "groom", "boy", "girl", "man", "woman", "human",
)

/**
 * Face-crop variant of [isNonHumanSubject]. Tight face crops of dolls, statues, paintings, and
 * museum figurines often carry painted hair, eyelashes, smiles, or "Portrait", so only direct
 * live-human identity labels veto a strong inanimate/artwork subject label (>= 0.68).
 */
internal fun isNonHumanFaceCrop(labels: List<ScoredLabel>): Boolean {
    if (labels.isEmpty()) return false
    val strongNonHuman = labels.any { scored ->
        scored.confidence >= 0.68f && nonHumanSubjectKeywords.any { matchKeyword(scored.text, it) }
    }
    if (!strongNonHuman) return false
    val strongHuman = labels.any { scored ->
        scored.confidence >= 0.70f && humanIdentityKeywords.any { matchKeyword(scored.text, it) }
    }
    return !strongHuman
}

private val nonCameraArtworkStems = Regex(
    """^(?:poster|fanart|landscape|backdrop|banner|clearart|disc|wallpaper|sticker|emoji|meme|cover)(?:[-_]\d+)?$""",
    RegexOption.IGNORE_CASE,
)

private val nonCameraArtworkLabels = listOf(
    "poster", "comics", "cartoon", "anime", "illustration", "drawing", "painting", "graphic design", "animation",
)

/**
 * Returns true for non-camera artwork/posters/media-scraper files (e.g. movie `poster.jpg`,
 * `fanart.jpg`, `landscape.jpg`, wallpapers, comics) so they are excluded from person indexing.
 * Real camera photos (carrying camera EXIF) and normal edited/WeChat family photos (`MEITU_`,
 * `mmexport`, `wx_camera`) are never rejected by this rule.
 */
internal fun isNonCameraArtwork(
    name: String,
    hasCameraExif: Boolean,
    labels: List<ScoredLabel> = emptyList(),
): Boolean {
    if (hasCameraExif) return false
    val stem = name.trim().substringBeforeLast('.')
    if (stem.isNotEmpty() && nonCameraArtworkStems.matches(stem)) return true
    return labels.any { scored ->
        scored.confidence >= 0.72f && nonCameraArtworkLabels.any { matchKeyword(scored.text, it) }
    }
}

/**
 * Returns true when on-device content labels strongly point to an inanimate face-like subject
 * (statue, pottery figurine, doll, plush toy, clock, poster, etc.) with no competing human signal.
 * Photos of a person holding a toy carry human labels too and are NOT rejected.
 */
internal fun isNonHumanSubject(labels: List<ScoredLabel>): Boolean {
    if (labels.isEmpty()) return false
    if (!hasNonHumanHint(labels)) return false
    val hasHuman = labels.any { scored ->
        scored.confidence >= 0.55f && humanSubjectKeywords.any { matchKeyword(scored.text, it) }
    }
    return !hasHuman
}
