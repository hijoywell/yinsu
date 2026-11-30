package com.yinsu.app.data.local

/** City-level label shared by photo details and location albums. Ignore district/POI text. */
internal fun chineseAdministrativeCity(vararg fields: String?): String? =
    fields.asSequence().mapNotNull { it?.trim() }.firstOrNull { it.endsWith("市") }
