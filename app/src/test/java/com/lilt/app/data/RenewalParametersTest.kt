package com.lilt.app.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RenewalParametersTest {
    private val device = LoginDevice("android", "udid", "1", "q16", "q36", "uid", "sid")
    private val legacy = JSONObject("""{
        "musicid":"4294967301","musickey":"old","loginType":2,"musickeyCreateTime":1,
        "keyExpiresIn":259200,"openid":"open","refresh_key":"renew","refresh_token":"refresh",
        "nick":"Listener","logo":"avatar"
    }""").put("device", device.toJson())

    @Test fun expiredModNineAccountCanRequestRenewalWithoutNewFields() {
        val session = MusicSession.fromJson(legacy)
        assertFalse(session.valid)
        assertTrue(session.canRefresh)
        val params = JSONObject(session.renewalParameters().toString())
        assertTrue(params.get("musicid") is Number)
        assertEquals(4294967301L, params.getLong("musicid"))
        assertEquals("4294967301", session.toJson().get("musicid"))
        assertEquals("", params.get("access_token"))
        assertEquals(0, params.get("expired_in"))
        assertEquals(2, params.get("loginMode"))
        assertEquals("renew", params.get("refresh_key"))
        assertFalse(params.has("str_musicid") || params.has("unionid"))
    }

    @Test fun qqOAuthExpiryAndMusicKeyLifetimeStaySeparateAfterRestart() {
        for (field in listOf("expired_at", "expired_in")) {
            val now = System.currentTimeMillis() / 1000
            val data = JSONObject(legacy.toString()).put("musickeyCreateTime", now)
                .put("access_token", "access").put(field, "3600")
            val body = JSONObject().put("code", 0).put("req", JSONObject().put("code", 0).put("data", data))
            val login = MusicSession.fromLoginResponse(body, 2)
            val restored = MusicSession.fromJson(JSONObject(login.toJson().toString()))
            assertEquals(login, restored)
            assertEquals(now + 259200, restored.expiresAt)
            val params = JSONObject(restored.renewalParameters().toString())
            assertEquals("access", params.get("access_token"))
            assertEquals(3600, params.get("expired_in"))
            assertFalse(params.has("expired_at"))
        }
    }

    @Test fun aPartialRefreshRotatesOnlyReturnedValues() {
        val session = MusicSession.fromJson(legacy).copy(accessToken = "access", accessTokenExpiry = 123)
        val reply = MusicSession(session.musicId, "new", 2, refreshKey = "new-refresh")
        val updated = session.mergeRenewal(reply)
        assertEquals(session.profile, updated.profile)
        assertEquals(device, updated.device)
        assertEquals("refresh", updated.refreshToken)
        assertEquals("new-refresh", updated.refreshKey)
        assertEquals("new", updated.musicKey)
        assertEquals("access", updated.accessToken)
        assertEquals(123L, updated.accessTokenExpiry)
        val rotated = session.mergeRenewal(reply.copy(accessToken = "new-access"))
        assertEquals(0L, rotated.accessTokenExpiry)
        assertEquals("new-access", rotated.renewalParameters().get("access_token"))
        val other = reply.copy(musicId = "555")
        assertEquals(other, session.mergeRenewal(other))
    }

    @Test fun wechatPreservesTheStringIdAndHasNoQqParameters() {
        val wx = MusicSession.fromJson(legacy).copy(loginType = 1, unionId = "union")
        val params = JSONObject(wx.renewalParameters().toString())
        assertEquals(wx.musicId, params.get("str_musicid"))
        assertEquals("union", params.get("unionid"))
        assertFalse(params.has("musicid") || params.has("access_token") || params.has("expired_in"))
    }

    @Test fun aGatewayErrorWithoutBusinessStatusPreservesTheCodeAndTheAccount() {
        for (code in listOf(10006, 1000, 104401)) {
            val error = assertThrows(MusicApiException::class.java) {
                MusicSession.fromLoginResponse(JSONObject().put("code", code), 2)
            }
            assertEquals(code, error.serviceCode)
            assertFalse(error.loginRejected)
        }
    }
}
