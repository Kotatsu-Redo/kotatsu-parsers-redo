package org.koitharu.kotatsu.parsers.site.all

import org.koitharu.kotatsu.parsers.util.urlDecode
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import java.util.zip.ZipException

/**
 * Read-only ZIP index backed by a complete byte array. It uses the central directory to find local
 * entries directly, so callers can inflate selected files without walking through preceding media.
 */
internal class IndexedZipArchive(private val bytes: ByteArray) {

	internal data class Entry(
		val name: String,
		val flags: Int,
		val method: Int,
		val compressedSize: Long,
		val uncompressedSize: Long,
		val localHeaderOffset: Long,
	)

	val entries: List<Entry> = readDirectory()
	private val entriesByName = LinkedHashMap<String, Entry>(entries.size)
	private val entriesByNameLower = HashMap<String, Entry>(entries.size)

	init {
		for (entry in entries) {
			entriesByName[entry.name] = entry
			entriesByNameLower.putIfAbsent(entry.name.lowercase(Locale.ROOT), entry)
		}
	}

	fun find(path: String): Entry? {
		val normalized = EpubReader.normalizeZipPath(path)
		entriesByName[normalized]?.let { return it }
		val decoded = normalized.urlDecode()
		entriesByName[decoded]?.let { return it }
		entriesByNameLower[normalized.lowercase(Locale.ROOT)]?.let { return it }
		return entriesByNameLower[decoded.lowercase(Locale.ROOT)]
	}

	/** Returns null for an entry over [maxBytes] or with an unsupported compression method. */
	fun read(entry: Entry, maxBytes: Int): ByteArray? {
		if (maxBytes < 0 || entry.uncompressedSize > maxBytes.toLong()) return null
		if (entry.flags and ENCRYPTED_FLAGS != 0) return null
		if (entry.compressedSize > bytes.size.toLong()) throw zipError("Invalid compressed size for ${entry.name}")
		if (entry.localHeaderOffset > Int.MAX_VALUE) throw zipError("ZIP entry offset is out of range")

		val headerOffset = entry.localHeaderOffset.toInt()
		checkRange(headerOffset.toLong(), LOCAL_HEADER_SIZE.toLong(), "Truncated local file header")
		if (u32(headerOffset) != LOCAL_FILE_HEADER_SIGNATURE) {
			throw zipError("Invalid local file header for ${entry.name}")
		}
		val localMethod = u16(headerOffset + 8)
		if (localMethod != entry.method) throw zipError("ZIP compression method mismatch for ${entry.name}")
		val nameLength = u16(headerOffset + 26)
		val extraLength = u16(headerOffset + 28)
		val dataOffset = headerOffset.toLong() + LOCAL_HEADER_SIZE + nameLength + extraLength
		checkRange(dataOffset, entry.compressedSize, "Truncated ZIP entry: ${entry.name}")
		val start = dataOffset.toInt()
		val compressedSize = entry.compressedSize.toInt()
		val expectedSize = entry.uncompressedSize.toInt()

		return when (entry.method) {
			METHOD_STORED -> {
				if (entry.compressedSize != entry.uncompressedSize) {
					throw zipError("Invalid stored ZIP entry size for ${entry.name}")
				}
				bytes.copyOfRange(start, start + compressedSize)
			}
			METHOD_DEFLATED -> inflate(entry.name, start, compressedSize, expectedSize, maxBytes)
			else -> null
		}
	}

	private fun readDirectory(): List<Entry> {
		if (bytes.size < EOCD_MIN_SIZE) throw zipError("Not a ZIP archive")
		val eocdOffset = findEndOfCentralDirectory()
		val diskNumber = u16(eocdOffset + 4)
		val centralDirectoryDisk = u16(eocdOffset + 6)
		val entriesOnDisk16 = u16(eocdOffset + 8)
		val entryCount16 = u16(eocdOffset + 10)
		val centralDirectorySize32 = u32(eocdOffset + 12)
		val centralDirectoryOffset32 = u32(eocdOffset + 16)

		var entryCount = entryCount16.toLong()
		var centralDirectorySize = centralDirectorySize32
		var centralDirectoryOffset = centralDirectoryOffset32
		val needsZip64 = entryCount16 == UINT16_MAX || entriesOnDisk16 == UINT16_MAX ||
			centralDirectorySize32 == UINT32_MAX || centralDirectoryOffset32 == UINT32_MAX
		if (needsZip64) {
			val zip64 = readZip64EndRecord(eocdOffset)
			if (zip64.diskNumber != 0L || zip64.centralDirectoryDisk != 0L ||
				zip64.entriesOnDisk != zip64.entryCount
			) {
				throw zipError("Multi-disk ZIP archives are not supported")
			}
			entryCount = zip64.entryCount
			centralDirectorySize = zip64.centralDirectorySize
			centralDirectoryOffset = zip64.centralDirectoryOffset
		} else if (diskNumber != 0 || centralDirectoryDisk != 0 || entriesOnDisk16 != entryCount16) {
			throw zipError("Multi-disk ZIP archives are not supported")
		}

		if (entryCount > MAX_ENTRIES) throw zipError("ZIP archive contains too many entries")
		checkRange(centralDirectoryOffset, centralDirectorySize, "Invalid ZIP central directory")
		if (centralDirectoryOffset + centralDirectorySize > eocdOffset.toLong()) {
			throw zipError("ZIP central directory overlaps its end record")
		}

		val result = ArrayList<Entry>(entryCount.toInt())
		var position = centralDirectoryOffset.toInt()
		val directoryEnd = (centralDirectoryOffset + centralDirectorySize).toInt()
		repeat(entryCount.toInt()) {
			if (position.toLong() + CENTRAL_HEADER_SIZE > directoryEnd ||
				u32(position) != CENTRAL_FILE_HEADER_SIGNATURE
			) {
				throw zipError("Invalid ZIP central directory entry")
			}
			val flags = u16(position + 8)
			val method = u16(position + 10)
			val compressedSize32 = u32(position + 20)
			val uncompressedSize32 = u32(position + 24)
			val nameLength = u16(position + 28)
			val extraLength = u16(position + 30)
			val commentLength = u16(position + 32)
			val diskStart16 = u16(position + 34)
			val localHeaderOffset32 = u32(position + 42)
			val recordEnd = position.toLong() + CENTRAL_HEADER_SIZE + nameLength + extraLength + commentLength
			if (recordEnd > directoryEnd.toLong()) throw zipError("Truncated ZIP central directory entry")

			val nameOffset = position + CENTRAL_HEADER_SIZE
			val name = decodeName(nameOffset, nameLength, flags)
			var compressedSize = compressedSize32
			var uncompressedSize = uncompressedSize32
			var localHeaderOffset = localHeaderOffset32
			var diskStart = diskStart16.toLong()
			if (compressedSize32 == UINT32_MAX || uncompressedSize32 == UINT32_MAX ||
				localHeaderOffset32 == UINT32_MAX || diskStart16 == UINT16_MAX
			) {
				val values = readZip64EntryExtra(
					extraOffset = nameOffset + nameLength,
					extraLength = extraLength,
					needUncompressedSize = uncompressedSize32 == UINT32_MAX,
					needCompressedSize = compressedSize32 == UINT32_MAX,
					needLocalHeaderOffset = localHeaderOffset32 == UINT32_MAX,
					needDiskStart = diskStart16 == UINT16_MAX,
				)
				values.uncompressedSize?.let { uncompressedSize = it }
				values.compressedSize?.let { compressedSize = it }
				values.localHeaderOffset?.let { localHeaderOffset = it }
				values.diskStart?.let { diskStart = it }
			}
			if (diskStart != 0L) throw zipError("Multi-disk ZIP archives are not supported")
			result.add(
				Entry(
					name = name,
					flags = flags,
					method = method,
					compressedSize = compressedSize,
					uncompressedSize = uncompressedSize,
					localHeaderOffset = localHeaderOffset,
				),
			)
			position = recordEnd.toInt()
		}
		return result
	}

	private fun readZip64EndRecord(eocdOffset: Int): Zip64EndRecord {
		val locatorOffset = eocdOffset - ZIP64_LOCATOR_SIZE
		checkRange(locatorOffset.toLong(), ZIP64_LOCATOR_SIZE.toLong(), "Missing ZIP64 locator")
		if (u32(locatorOffset) != ZIP64_LOCATOR_SIGNATURE) throw zipError("Missing ZIP64 locator")
		if (u32(locatorOffset + 4) != 0L || u32(locatorOffset + 16) != 1L) {
			throw zipError("Multi-disk ZIP archives are not supported")
		}
		val recordOffset = u64(locatorOffset + 8)
		checkRange(recordOffset, ZIP64_END_MIN_SIZE.toLong(), "Truncated ZIP64 end record")
		val offset = recordOffset.toInt()
		if (u32(offset) != ZIP64_END_SIGNATURE) throw zipError("Invalid ZIP64 end record")
		val recordSize = u64(offset + 4)
		if (recordSize < ZIP64_END_MIN_SIZE - 12L || recordSize > bytes.size.toLong()) {
			throw zipError("Invalid ZIP64 end record size")
		}
		checkRange(recordOffset, ZIP64_END_FIXED_SIZE + recordSize, "Truncated ZIP64 end record")
		return Zip64EndRecord(
			diskNumber = u32(offset + 16),
			centralDirectoryDisk = u32(offset + 20),
			entriesOnDisk = u64(offset + 24),
			entryCount = u64(offset + 32),
			centralDirectorySize = u64(offset + 40),
			centralDirectoryOffset = u64(offset + 48),
		)
	}

	private fun readZip64EntryExtra(
		extraOffset: Int,
		extraLength: Int,
		needUncompressedSize: Boolean,
		needCompressedSize: Boolean,
		needLocalHeaderOffset: Boolean,
		needDiskStart: Boolean,
	): Zip64EntryValues {
		var position = extraOffset
		val end = extraOffset + extraLength
		while (position + 4 <= end) {
			val id = u16(position)
			val size = u16(position + 2)
			val valueStart = position + 4
			if (valueStart.toLong() + size > end.toLong()) throw zipError("Invalid ZIP extra field")
			if (id == ZIP64_EXTRA_ID) {
				var cursor = valueStart
				fun take64(): Long {
					if (cursor.toLong() + 8 > valueStart.toLong() + size) {
						throw zipError("Truncated ZIP64 entry extra field")
					}
					return u64(cursor).also { cursor += 8 }
				}
				fun take32(): Long {
					if (cursor.toLong() + 4 > valueStart.toLong() + size) {
						throw zipError("Truncated ZIP64 entry extra field")
					}
					return u32(cursor).also { cursor += 4 }
				}
				return Zip64EntryValues(
					uncompressedSize = if (needUncompressedSize) take64() else null,
					compressedSize = if (needCompressedSize) take64() else null,
					localHeaderOffset = if (needLocalHeaderOffset) take64() else null,
					diskStart = if (needDiskStart) take32() else null,
				)
			}
			position = valueStart + size
		}
		throw zipError("Missing ZIP64 entry extra field")
	}

	private fun findEndOfCentralDirectory(): Int {
		val lowerBound = (bytes.size - EOCD_MIN_SIZE - UINT16_MAX).coerceAtLeast(0)
		var position = bytes.size - EOCD_MIN_SIZE
		while (position >= lowerBound) {
			if (u32(position) == EOCD_SIGNATURE) {
				val commentLength = u16(position + 20)
				if (position.toLong() + EOCD_MIN_SIZE + commentLength == bytes.size.toLong()) return position
			}
			position--
		}
		throw zipError("Not a ZIP archive (end record not found)")
	}

	private fun decodeName(offset: Int, length: Int, flags: Int): String {
		val charset = if (flags and UTF8_FLAG != 0) StandardCharsets.UTF_8 else CP437
		return String(bytes, offset, length, charset)
	}

	private fun inflate(name: String, offset: Int, compressedSize: Int, expectedSize: Int, maxBytes: Int): ByteArray? {
		val inflater = Inflater(true)
		try {
			inflater.setInput(bytes, offset, compressedSize)
			val output = ByteArrayOutputStream(minOf(expectedSize, INITIAL_INFLATE_BUFFER_SIZE))
			val buffer = ByteArray(INFLATE_BUFFER_SIZE)
			var total = 0
			while (!inflater.finished()) {
				val count = inflater.inflate(buffer)
				if (count > 0) {
					total += count
					if (total > maxBytes) return null
					output.write(buffer, 0, count)
				} else if (inflater.finished()) {
					break
				} else if (inflater.needsDictionary() || inflater.needsInput()) {
					throw zipError("Truncated deflated ZIP entry: $name")
				} else {
					throw zipError("Unable to inflate ZIP entry: $name")
				}
			}
			if (total != expectedSize) throw zipError("Invalid uncompressed size for $name")
			return output.toByteArray()
		} catch (e: DataFormatException) {
			throw zipError("Corrupt deflated ZIP entry: $name", e)
		} finally {
			inflater.end()
		}
	}

	private fun checkRange(offset: Long, length: Long, message: String) {
		if (offset < 0 || length < 0 || offset > bytes.size.toLong() || length > bytes.size.toLong() - offset) {
			throw zipError(message)
		}
	}

	private fun u16(offset: Int): Int =
		(bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

	private fun u32(offset: Int): Long =
		u16(offset).toLong() or (u16(offset + 2).toLong() shl 16)

	private fun u64(offset: Int): Long {
		val low = u32(offset)
		val high = u32(offset + 4)
		if (high > Int.MAX_VALUE.toLong()) throw zipError("ZIP archive offset exceeds supported range")
		return low or (high shl 32)
	}

	private fun zipError(message: String, cause: Throwable? = null): ZipException =
		ZipException(message).also { if (cause != null) it.initCause(cause) }

	private data class Zip64EndRecord(
		val diskNumber: Long,
		val centralDirectoryDisk: Long,
		val entriesOnDisk: Long,
		val entryCount: Long,
		val centralDirectorySize: Long,
		val centralDirectoryOffset: Long,
	)

	private data class Zip64EntryValues(
		val uncompressedSize: Long?,
		val compressedSize: Long?,
		val localHeaderOffset: Long?,
		val diskStart: Long?,
	)

	private companion object {
		const val LOCAL_FILE_HEADER_SIGNATURE = 0x04034b50L
		const val CENTRAL_FILE_HEADER_SIGNATURE = 0x02014b50L
		const val EOCD_SIGNATURE = 0x06054b50L
		const val ZIP64_END_SIGNATURE = 0x06064b50L
		const val ZIP64_LOCATOR_SIGNATURE = 0x07064b50L
		const val ZIP64_EXTRA_ID = 0x0001
		const val METHOD_STORED = 0
		const val METHOD_DEFLATED = 8
		const val UTF8_FLAG = 1 shl 11
		const val ENCRYPTED_FLAGS = (1 shl 0) or (1 shl 6) or (1 shl 13)
		const val LOCAL_HEADER_SIZE = 30
		const val CENTRAL_HEADER_SIZE = 46
		const val EOCD_MIN_SIZE = 22
		const val ZIP64_LOCATOR_SIZE = 20
		const val ZIP64_END_MIN_SIZE = 56
		const val ZIP64_END_FIXED_SIZE = 12L
		const val UINT16_MAX = 0xffff
		const val UINT32_MAX = 0xffffffffL
		const val MAX_ENTRIES = 100_000L
		const val INITIAL_INFLATE_BUFFER_SIZE = 64 * 1024
		const val INFLATE_BUFFER_SIZE = 8192
		val CP437: Charset = Charset.forName("IBM437")
	}
}
