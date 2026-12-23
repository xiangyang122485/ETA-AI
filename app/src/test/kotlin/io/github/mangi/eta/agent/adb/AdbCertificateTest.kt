package io.github.mangi.eta.agent.adb

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.RSAKeyGenParameterSpec
import java.util.Date
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbCertificateTest {

    private fun keyPair() = KeyPairGenerator.getInstance("RSA").run {
        initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
        generateKeyPair()
    }

    @Test
    fun `self signed certificate verifies against its own public key`() {
        val pair = keyPair()
        val certificate = AdbCertificate.selfSigned("Eta", pair)

        assertNotNull(certificate)
        assertEquals(3, certificate.version)
        certificate.verify(pair.public)
        assertEquals("SHA256withRSA", certificate.sigAlgName)
    }

    @Test
    fun `verify fails against an unrelated public key`() {
        val certificate = AdbCertificate.selfSigned("Eta", keyPair())

        val verified = runCatching { certificate.verify(keyPair().public) }
        assertTrue(verified.isFailure)
    }

    @Test
    fun `subject equals issuer and validity brackets now`() {
        val certificate = AdbCertificate.selfSigned("Eta", keyPair())
        assertEquals(certificate.subjectX500Principal, certificate.issuerX500Principal)
        assertEquals("CN=Eta", certificate.subjectX500Principal.name)
        assertTrue(certificate.notBefore.before(Date()))
        assertTrue(certificate.notAfter.after(Date()))
    }

    @Test
    fun `certificate encodes the requested common name even when it needs long-form lengths`() {
        // 名字长到内容超过 127 字节时会走 DER 长格式长度，这里专门覆盖那条分支。
        val longName = "Eta-" + "x".repeat(200)
        val pair = keyPair()
        val certificate = AdbCertificate.selfSigned(longName, pair)

        assertTrue(certificate.subjectX500Principal.name.contains("xxx"))
        certificate.verify(pair.public)
    }
}

class AdbMessageTest {

    @Test
    fun `header round trips little endian`() {
        val message = AdbMessage(AdbProtocol.A_CNXN, 0x01000001, 4096, "host::".toByteArray())
        val bytes = message.toByteArray()

        assertEquals(AdbMessage.HEADER_LENGTH + "host::".length, bytes.size)
        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(AdbProtocol.A_CNXN, buffer.int)
        assertEquals(0x01000001, buffer.int)
        assertEquals(4096, buffer.int)
        assertEquals("host::".length, buffer.int)
    }

    @Test
    fun `magic is the bitwise complement of command`() {
        val message = AdbMessage(AdbProtocol.A_OPEN, 1, 0, "shell:id")
        assertEquals(AdbProtocol.A_OPEN xor -0x1, message.magic)
    }

    @Test
    fun `service string keeps its trailing terminator`() {
        val message = AdbMessage(AdbProtocol.A_OPEN, 1, 0, "shell:id")
        assertArrayEquals("shell:id".toByteArray() + 0.toByte(), message.data)
    }

    @Test
    fun `checksum is an unsigned byte sum not a real crc`() {
        val message = AdbMessage(AdbProtocol.A_WRTE, 1, 2, byteArrayOf(0xFF.toByte(), 0x01))
        assertEquals(0xFF + 1, message.dataChecksum)
    }

    @Test
    fun `validation ignores the checksum field because live adbd sends zero`() {
        // 真机第一帧实测：A_CNXN 的 checksum 字段是 0，负载却有几百字节横幅（见 AdbWireProbeTest 报告）。
        val banner = "device::ro.product.name=TESTDEV;ro.product.model=TESTMODEL;features=shell_v2,cmd".toByteArray()
        val message = AdbMessage(
            AdbProtocol.A_CNXN, 0x01000001, AdbProtocol.A_MAXDATA_LIMIT,
            banner.size, 0, AdbProtocol.A_CNXN xor -0x1, banner,
        )

        assertTrue(message.validate())
    }

    @Test
    fun `validation rejects a length that disagrees with the payload`() {
        val message = AdbMessage(AdbProtocol.A_WRTE, 1, 2, byteArrayOf(1, 2, 3, 4))
        assertTrue(message.validate())

        val truncated = AdbMessage(
            message.command, message.arg0, message.arg1,
            message.dataLength - 1, message.dataChecksum, message.magic,
            message.data,
        )
        assertFalse(truncated.validate())
    }

    @Test
    fun `payload free control message keeps a zero length and valid checksum`() {
        val message = AdbMessage(AdbProtocol.A_OKAY, 7, 8)
        assertEquals(0, message.dataLength)
        assertEquals(0, message.dataChecksum)
        assertTrue(message.validate())
        assertEquals(AdbMessage.HEADER_LENGTH, message.toByteArray().size)
    }

    @Test
    fun `validation rejects a mismatched magic`() {
        val message = AdbMessage(AdbProtocol.A_OKAY, 7, 8, ByteArray(0))
        val wrongMagic = AdbMessage(
            message.command, message.arg0, message.arg1,
            message.dataLength, message.dataChecksum, message.magic xor 1, null,
        )
        assertFalse(wrongMagic.validate())
    }
}
