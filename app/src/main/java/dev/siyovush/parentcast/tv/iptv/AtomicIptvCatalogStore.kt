package dev.siyovush.parentcast.tv.iptv

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

interface IptvCatalogStore {
    fun read(): IptvCatalog
    fun write(catalog: IptvCatalog)
}

class AtomicIptvCatalogStore(private val file: File) : IptvCatalogStore {
    @Synchronized
    override fun read(): IptvCatalog {
        if (!file.isFile) return IptvCatalog.Empty
        val serialized = String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)
        return IptvCatalogCodec.decode(serialized)
    }

    @Synchronized
    override fun write(catalog: IptvCatalog) {
        val target = file.toPath().toAbsolutePath()
        val parent = target.parent ?: throw IllegalArgumentException("IPTV catalog file has no parent")
        Files.createDirectories(parent)
        val temporary = Files.createTempFile(parent, file.name, ".tmp")
        try {
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(IptvCatalogCodec.encode(catalog).toByteArray(StandardCharsets.UTF_8))
                output.fd.sync()
            }
            Files.move(
                temporary,
                target,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
