package dev.slimevr.desktop.ipc

import okio.Buffer
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class UnixFramingTest {
	@Test
	fun `multiple frames larger than an Okio segment arrive intact and drain the source`() {
		val directory = Files.createTempDirectory("slimevr-framing-")
		val path = directory.resolve("ipc")
		try {
			ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
				server.bind(UnixDomainSocketAddress.of(path))
				SocketChannel.open(StandardProtocolFamily.UNIX).use { client ->
					client.connect(UnixDomainSocketAddress.of(path))
					server.accept().use { accepted ->
						val writer = FramedWriter(accepted)
						for (size in listOf(32001, 48003, 17)) {
							val expected = ByteArray(size) { ((it * 17 + size) % 251).toByte() }
							val source = Buffer().write(expected)
							val sent = CompletableFuture.runAsync { writer.write(source) }
							val received = ByteBuffer.allocate(size + 4).order(ByteOrder.LITTLE_ENDIAN)
							while (received.hasRemaining()) check(client.read(received) >= 0)
							sent.get(5, TimeUnit.SECONDS)
							received.flip()
							assertEquals(size + 4, received.int)
							assertContentEquals(expected, ByteArray(size).also { received.get(it) })
							assertEquals(0L, source.size)
						}
					}
				}
			}
		} finally {
			Files.deleteIfExists(path)
			Files.deleteIfExists(directory)
		}
	}
}
