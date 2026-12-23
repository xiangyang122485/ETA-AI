package io.github.mangi.eta.agent.cloud

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudDriveWireTest {

    @Test
    fun codeChallengeMatchesOfficialExample() {
        // 官方文档里 code_verifier 与 code_challenge 是一对，且明确要求 url_safe、不带补位。
        assertEquals(
            "THHodGWg-FZfv8XYz7QArNGIK_aVomSHPldlSOTUtkw",
            Pan115Wire.codeChallenge("IGKN6CJanWxCDPDhHZJrhswQdlcPBGLqExkhyujysXaQ4fJKBk_6dlPJo47s"),
        )
        assertEquals(
            "ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0",
            Pan115Wire.codeChallenge("abc"),
        )
    }

    @Test
    fun deviceCodeRequiresUidSignAndContent() {
        val login = Pan115Wire.parseDeviceCode(
            JSONObject("""{"state":1,"data":{"uid":"u1","time":1743573053,"sign":"s1","qrcode":"https://q.115.com/x"}}"""),
        )
        assertEquals(QrLogin("u1", 1743573053L, "s1", "https://q.115.com/x"), login)

        val error = assertThrows(CloudDriveException::class.java) {
            Pan115Wire.parseDeviceCode(JSONObject("""{"state":0,"message":"应用不存在"}"""))
        }
        assertEquals("CLOUD_DRIVE_BAD_RESPONSE", error.code)

        // 真机实测：应用无效时 data 是空对象，原因只在 message 里。
        val invalidApp = assertThrows(CloudDriveException::class.java) {
            Pan115Wire.parseDeviceCode(
                JSONObject("""{"state":0,"code":40140107,"data":{},"message":"应用不存在"}"""),
            )
        }
        assertEquals("CLOUD_DRIVE_BAD_RESPONSE", invalidApp.code)
        assertTrue(invalidApp.message!!.contains("应用不存在"))

        val noDetail = assertThrows(CloudDriveException::class.java) {
            Pan115Wire.parseDeviceCode(JSONObject("""{"data":{"uid":"u1"}}"""))
        }
        assertEquals("115 返回的二维码数据不完整", noDetail.message)
    }

    @Test
    fun qrStatusMapsWaitingScannedConfirmedAndExpired() {
        assertEquals(QrLoginState.Waiting, status(0))
        assertEquals(QrLoginState.Scanned, status(1))
        assertEquals(QrLoginState.Confirmed, status(2))
        // 过期时 status 不再前进，只能靠 msg 认出来。
        assertEquals(QrLoginState.Expired, status(4, "二维码已过期"))
        assertEquals(QrLoginState.Waiting, status(-1))
    }

    @Test
    fun tokenParsingFallsBackToDocumentedLifetime() {
        val token = Pan115Wire.parseToken(
            JSONObject("""{"state":1,"data":{"access_token":"a","refresh_token":"r"}}"""),
        )
        assertEquals("a", token.accessToken)
        assertEquals("r", token.refreshToken)
        assertEquals(7_200L, token.expiresInSeconds)

        val missing = assertThrows(CloudDriveException::class.java) {
            Pan115Wire.parseToken(JSONObject("""{"state":0,"message":"code 已使用"}"""))
        }
        assertEquals("CLOUD_DRIVE_AUTH_FAILED", missing.code)
    }

    @Test
    fun fileListCarriesPickCodeAndOffsetCursor() {
        val page = Pan115Wire.parseFiles(
            JSONObject(
                """
                {"state":true,"count":3,"offset":0,"limit":2,"data":[
                  {"fid":"100","fn":"电影","fc":"0","fs":0,"pc":""},
                  {"fid":"101","fn":"a.mkv","fc":"1","fs":2048,"pc":"abc","sha1":"s","upt":1700000000},
                  {"fc":"1","fn":"没有 fid"}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals(2, page.entries.size)
        assertEquals("100", page.entries[0].id)
        assertTrue(page.entries[0].directory)
        assertFalse(page.entries[1].directory)
        assertEquals("abc", page.entries[1].pickCode)
        assertEquals(1_700_000_000_000L, page.entries[1].updatedAtMillis)
        assertEquals("2", page.nextCursor)
        assertEquals(3L, page.total)
    }

    @Test
    fun fileListStopsWhenOffsetReachesCount() {
        val page = Pan115Wire.parseFiles(
            JSONObject("""{"state":true,"count":2,"offset":2,"limit":2,"data":[]}"""),
        )
        assertTrue(page.entries.isEmpty())
        assertNull(page.nextCursor)
    }

    @Test
    fun downloadUrlPicksEntryByPickCode() {
        val json = JSONObject(
            """
            {"state":true,"data":{
              "f1":{"file_name":"a.mkv","pick_code":"p1","url":{"url":"https://d/1"}},
              "f2":{"file_name":"b.mkv","pick_code":"p2","url":{"url":"https://d/2"}}
            }}
            """.trimIndent(),
        )
        assertEquals("https://d/2", Pan115Wire.parseDownloadUrl(json, "p2"))
        assertEquals("https://d/1", Pan115Wire.parseDownloadUrl(json, ""))
    }

    @Test
    fun offlineAddKeepsPerUrlResult() {
        val result = Pan115Wire.parseOfflineAdd(
            JSONObject(
                """
                {"state":true,"data":[
                  {"state":true,"url":"https://a/1","info_hash":"h1"},
                  {"state":false,"url":"https://a/2","message":"任务已存在"}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals(2, result.length())
        assertTrue(result.getJSONObject(0).getBoolean("ok"))
        assertFalse(result.getJSONObject(1).getBoolean("ok"))
        assertEquals("任务已存在", result.getJSONObject(1).getString("message"))
    }

    @Test
    fun offlineTasksParseNestedData() {
        val tasks = Pan115Wire.parseOfflineTasks(
            JSONObject(
                """
                {"state":true,"data":{"page":1,"tasks":[
                  {"info_hash":"h1","name":"a","size":1024,"percentDone":42,"status":1,"add_time":1700000000}
                ]}}
                """.trimIndent(),
            ),
        )
        assertEquals(1, tasks.size)
        assertEquals("h1", tasks[0].id)
        assertEquals(42, tasks[0].progressPercent)
        assertEquals(1_700_000_000_000L, tasks[0].addedAtMillis)
    }

    @Test
    fun authFailureCoversDocumentedTokenErrors() {
        assertTrue(Pan115Wire.isAuthFailure(response(401, JSONObject("""{"code":40140123,"message":"access_token 格式错误"}"""))))
        assertTrue(Pan115Wire.isAuthFailure(response(200, JSONObject("""{"state":false,"code":99,"message":"令牌失效"}"""))))
        assertFalse(Pan115Wire.isAuthFailure(response(200, JSONObject("""{"state":false,"code":500,"message":"服务器繁忙"}"""))))
    }

    @Test
    fun pan123TokenReadsOffsetDateAndRejectsPastExpiry() {
        val token = Pan123Wire.parseToken(
            JSONObject("""{"code":0,"data":{"accessToken":"a","expiredAt":"2026-12-17T10:00:00+08:00"}}"""),
            1_700_000_000_000L,
        )
        assertEquals("a", token.accessToken)
        assertTrue(token.expiresAtMillis > 1_700_000_000_000L)

        val expired = Pan123Wire.parseToken(
            JSONObject("""{"code":0,"data":{"accessToken":"a","expiredAt":"2020-01-01T00:00:00+08:00"}}"""),
            1_800_000_000_000L,
        )
        assertEquals(0L, expired.expiresAtMillis)
    }

    @Test
    fun pan123FileListSkipsZeroIdsAndUsesLastFileIdCursor() {
        val page = Pan123Wire.parseFiles(
            JSONObject(
                """
                {"code":0,"data":{"lastFileId":900,"fileList":[
                  {"fileId":12,"filename":"dir","type":1,"size":0,"updateAt":"2026-11-17 09:30:00"},
                  {"fileId":13,"filename":"a.mp4","type":0,"size":99,"etag":"e"},
                  {"fileId":0,"filename":"坏数据"}
                ]}}
                """.trimIndent(),
            ),
        )
        assertEquals(2, page.entries.size)
        assertTrue(page.entries[0].directory)
        assertEquals(1_794_879_000_000L, page.entries[0].updatedAtMillis)
        assertEquals("900", page.nextCursor)
    }

    @Test
    fun pan123RejectionsCarryActionableCodes() {
        val direct = assertThrows(CloudDriveException::class.java) {
            Pan123Wire.parseDirectLink(JSONObject("""{"code":0,"data":{}}"""))
        }
        assertEquals("CLOUD_DRIVE_DIRECT_LINK_UNAVAILABLE", direct.code)

        val offline = assertThrows(CloudDriveException::class.java) {
            Pan123Wire.parseOfflineAdd(JSONObject("""{"code":0,"data":{}}"""))
        }
        assertEquals("CLOUD_DRIVE_OFFLINE_REJECTED", offline.code)

        assertEquals("CLOUD_DRIVE_RATE_LIMITED", Pan123Wire.apiError(response(429, JSONObject("{}"))).code)
        assertEquals("CLOUD_DRIVE_SESSION_EXPIRED", Pan123Wire.apiError(response(401, JSONObject("{}"))).code)
    }

    @Test
    fun pan123UserInfoSumsPermanentAndTemporarySpace() {
        val account = Pan123Wire.parseUserInfo(
            JSONObject(
                """
                {"code":0,"data":{"uid":7,"nickname":"阿七","vip":true,
                  "spaceUsed":1024,"spacePermanent":2048,"spaceTemp":512}}
                """.trimIndent(),
            ),
        )
        assertEquals("阿七", account.displayName)
        assertEquals("7", account.userId)
        assertEquals("VIP", account.vipLevel)
        assertEquals(2560L, account.totalBytes)
        assertEquals(1024L, account.usedBytes)
    }

    @Test
    fun providerIdsAreTheOnesModelsSee() {
        assertEquals(CloudDriveProvider.Pan115, CloudDriveProvider.fromId("115"))
        assertEquals(CloudDriveProvider.Pan123, CloudDriveProvider.fromId(" 123 "))
        assertNull(CloudDriveProvider.fromId("aliyun"))
        assertEquals(2, JSONArray(CloudDriveProvider.entries.map { it.id }).length())
    }

    private fun status(code: Int, message: String = ""): QrLoginState =
        Pan115Wire.parseQrStatus(
            JSONObject().put("state", 1).put("data", JSONObject().put("status", code).put("msg", message)),
        ).state

    private fun response(status: Int, json: JSONObject): CloudHttp.CloudResponse =
        CloudHttp.CloudResponse(status, json)
}
