package cn.lemonit.paperplane.kit

import cn.lemonit.paperplane.kit.update.AppUpdate
import cn.lemonit.paperplane.kit.update.Ed25519
import cn.lemonit.paperplane.kit.update.ServerUpdateStatus
import cn.lemonit.paperplane.kit.update.UpdateAsset
import cn.lemonit.paperplane.kit.update.UpdateManifest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.random.Random

// 自动升级（主仓库 docs/update.md）：Ed25519 验签、清单解析、版本比较、下载来源顺序、文件校验。
class UpdateTest {
    private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // RFC 8032 第 7.1 节测试向量 1～3
    @Test
    fun rfc8032Vectors() {
        val cases = listOf(
            Triple(
                "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            ),
            Triple(
                "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
            ),
            Triple(
                "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025", "af82",
                "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
            ),
        )
        for ((pk, msg, sig) in cases) {
            assertTrue("vector $pk", Ed25519.verify(hex(pk), hex(msg), hex(sig)))
            // 改一位消息 / 签名 / 公钥都要失败
            assertFalse(Ed25519.verify(hex(pk), hex(msg) + byteArrayOf(1), hex(sig)))
            val bad = hex(sig).also { it[10] = (it[10].toInt() xor 0x01).toByte() }
            assertFalse(Ed25519.verify(hex(pk), hex(msg), bad))
            val badPk = hex(pk).also { it[0] = (it[0].toInt() xor 0x01).toByte() }
            assertFalse(Ed25519.verify(badPk, hex(msg), hex(sig)))
        }
    }

    // 和 JDK 自带的 Ed25519 随机交叉核对（签名用 JDK，验签用我们的）
    @Test
    fun crossCheckWithJdk() {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val rnd = Random(20261201)
        repeat(60) { i ->
            val kp = kpg.generateKeyPair()
            val pub = kp.public.encoded.takeLast(32).toByteArray() // X.509 SubjectPublicKeyInfo 的最后 32 字节是原始公钥
            val msg = rnd.nextBytes(rnd.nextInt(0, 2000))
            val sig = Signature.getInstance("Ed25519").run {
                initSign(kp.private)
                update(msg)
                sign()
            }
            assertTrue("case $i", Ed25519.verify(pub, msg, sig))
            if (msg.isNotEmpty()) {
                val tampered = msg.copyOf().also { it[rnd.nextInt(msg.size)] = (it[0].toInt() + 1).toByte() }
                if (!tampered.contentEquals(msg)) assertFalse("tampered $i", Ed25519.verify(pub, tampered, sig))
            }
        }
    }

    @Test
    fun rejectsMalformedInput() {
        assertFalse(Ed25519.verify(ByteArray(31), ByteArray(0), ByteArray(64)))
        assertFalse(Ed25519.verify(ByteArray(32), ByteArray(0), ByteArray(63)))
        // S ≥ L（可塑签名）
        val pk = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val sig = ByteArray(64) { 0xff.toByte() }
        assertFalse(Ed25519.verify(pk, ByteArray(0), sig))
    }

    // 夹具：CI 一样用 openssl pkeyutl -sign -rawin 签的（测试用一次性密钥，私钥没有保存）
    @Test
    fun verifiesManifestSignedByOpenssl() {
        val body = Fixtures.text("update/update.json").toByteArray()
        val sig = Fixtures.text("update/update.json.sig")
        val pub = Fixtures.text("update/test-public-key.txt").trim()
        val m = AppUpdate.parseVerified(body, sig, pub)
        assertNotNull(m)
        m!!
        assertEquals("lemon-paperplane-mobile", m.product)
        assertEquals("0.1.42", m.version)
        assertEquals(1042L, m.versionCode)
        assertEquals("LemonPaperplane-0.1.42-android.apk", m.apk?.name)
        assertEquals(11L, m.apk?.size)
        // 改清单一个字节、换公钥（正式公钥）都不认
        val tampered = Fixtures.text("update/update.json").replace("0.1.42", "0.1.99").toByteArray()
        assertNull(AppUpdate.parseVerified(tampered, sig, pub))
        assertNull(AppUpdate.parseVerified(body, sig))
        assertNull(AppUpdate.parseVerified(body, "not base64!", pub))
    }

    @Test
    fun productionPublicKeyIsValid() {
        val raw = Base64.getDecoder().decode(AppUpdate.PUBLIC_KEY)
        assertEquals(32, raw.size)
    }

    @Test
    fun versionComparison() {
        assertTrue(AppUpdate.versionNewer("0.1.15", "0.1.14"))
        assertFalse(AppUpdate.versionNewer("0.1.14", "0.1.14"))
        assertFalse(AppUpdate.versionNewer("0.1.9", "0.1.10"))
        assertTrue(AppUpdate.versionNewer("0.2.0", "0.1.99"))
        assertFalse(AppUpdate.versionNewer("0.1.15", "dev"))
        val m = UpdateManifest(version = "0.1.40", versionCode = 1040)
        assertTrue(AppUpdate.isNewer(m, 1039, "0.1.39"))
        assertFalse(AppUpdate.isNewer(m, 1040, "0.1.40"))
        // 以前的构建 versionCode 是 100 + 构建序号，比 1000 起的新编号小：能收到更新
        assertTrue(AppUpdate.isNewer(m, 135, "0.1.0"))
        // 清单没有 versionCode 时按版本号
        assertTrue(AppUpdate.isNewer(UpdateManifest(version = "0.1.41"), 9999, "0.1.40"))
    }

    @Test
    fun candidateOrder() {
        val c = AppUpdate.candidates("update.json")
        assertEquals(listOf("product.lemonit.cn") + List(3) { "github" } + listOf("gh-proxy.com", "ghfast.top", "ghproxy.net"), c.map { it.label })
        assertEquals(AppUpdate.PORTAL_BASE + "update.json", c[0].url)
        assertEquals(AppUpdate.RELEASE_BASE + "update.json", c[1].url)
        assertEquals("https://gh-proxy.com/" + AppUpdate.RELEASE_BASE + "update.json", c[4].url)
        // 清单是从镜像下到的：安装包先走那个镜像，再官网，最后再试一次 GitHub
        val p = AppUpdate.candidates("x.apk", prefer = "ghfast.top")
        assertEquals(listOf("ghfast.top", "product.lemonit.cn", "gh-proxy.com", "ghproxy.net", "github"), p.map { it.label })
        // 不走官网时（portal = null）和以前一样
        assertEquals(List(3) { "github" } + listOf("gh-proxy.com", "ghfast.top", "ghproxy.net"), AppUpdate.candidates("a", portal = null).map { it.label })
    }

    @Test
    fun fileChecksum() {
        val f = File.createTempFile("apk", ".bin").apply { writeText("hello world"); deleteOnExit() }
        val good = UpdateAsset("a.apk", 11, "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9")
        assertTrue(AppUpdate.fileMatches(f, good))
        assertFalse(AppUpdate.fileMatches(f, good.copy(size = 12)))
        assertFalse(AppUpdate.fileMatches(f, good.copy(sha256 = "00" + good.sha256.drop(2))))
        assertEquals("a_b.apk", AppUpdate.safeName("a/b.apk"))
    }

    @Test
    fun serverUpdateStatusAndOps() = runBlocking {
        val st = PaperplaneJson.decodeFromString(
            ServerUpdateStatus.serializer(),
            """{"current":"0.1.15","kind":"windows-setup","supported":true,"state":"ready","latest":{"version":"0.1.18","notes":"x","size":9000000},"percent":100,"auto":true,"extra":1}""",
        )
        assertTrue(st.offersUpgrade)
        assertEquals("0.1.18", st.latest?.version)
        assertFalse(st.copy(supported = false).offersUpgrade)
        assertFalse(st.copy(state = "uptodate").offersUpgrade)
        assertFalse(st.copy(state = "applying").offersUpgrade)

        val api = FakeOpCaller { op, _ ->
            when (op) {
                "update.status", "update.apply" -> PaperplaneJson.encodeToJsonElement(ServerUpdateStatus.serializer(), st)
                else -> error(op)
            }
        }
        assertEquals("0.1.15", api.updateStatus().current)
        api.updateApply()
        val call = api.calls.last()
        assertEquals("update.apply", call.op)
        assertEquals(JsonPrimitive("background"), call.input.jsonObject["relaunch"])
    }
}
