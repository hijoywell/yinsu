package com.yinsu.app.ui.search

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoLocationAlbumsTest {
    @Test fun keepsTheReverseGeocoderCityTextWithoutManualAliases() {
        assertEquals("希姆基", normalizeCityName("希姆基", 55.89, 37.44))
        assertEquals("乌克兰克里米亚自治共和国", normalizeCityName("乌克兰克里米亚自治共和国", 45.05, 33.98))
        assertEquals("莫斯科市", normalizeCityName("莫斯科市", 55.75, 37.61))
    }

    @Test fun usesTheSameAdministrativeCityExtractionAsPhotoDetails() {
        assertEquals("深圳市", geocodedAdministrativeCity("广东省", "深圳市", "宝安区"))
        assertEquals("东莞市", geocodedAdministrativeCity("广东省", "黄江镇", "东莞市"))
        assertEquals("广州市", geocodedAdministrativeCity("广东省", "广州市", "天河区"))
        assertEquals("Khimki", geocodedAdministrativeCity("Moscow Oblast", "Khimki", "Moscow Oblast"))
        assertEquals("Autonomous Republic of Crimea", geocodedAdministrativeCity("Crimea", "Autonomous Republic of Crimea", null))
        assertEquals(null, geocodedAdministrativeCity("广东省", null, "宝安区"))
    }
}
