package dev.reader;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.springframework.http.HttpStatus;

final class FilePayload {
	private FilePayload() {}
	static byte[] read(InputStream input, FileCatalog.Metadata file, int pixels) throws IOException {
		byte[] data = input.readNBytes(Math.toIntExact(file.size() + 1));
		if (data.length != file.size() || !sha256(data).equals(file.sha256())) throw FileCatalog.error(HttpStatus.BAD_REQUEST);
		try {
			if ("application/pdf".equals(file.mediaType())) {
				try (var buffer = new RandomAccessReadBuffer(data); var pdf = new PDFParser(buffer).parse(false)) {
					if (pdf.getNumberOfPages() < 1) throw new IOException("Empty PDF");
				}
			} else {
				image(data, file.mediaType(), pixels);
			}
		} catch (IOException | RuntimeException invalid) {
			throw FileCatalog.error(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
		}
		return data;
	}
	static String sha256(byte[] bytes) {
		try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
		catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
	}
	private static void image(byte[] data, String mediaType, int pixels) throws IOException {
		try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
			var readers = ImageIO.getImageReaders(stream);
			if (!readers.hasNext()) throw new IOException("Unknown image");
			var reader = readers.next();
			try {
				if (!mediaType.equals("image/" + reader.getFormatName().toLowerCase(Locale.ROOT))) throw new IOException("Type mismatch");
				reader.setInput(stream, true, true);
				if (reader.getWidth(0) > pixels || reader.getHeight(0) > pixels) throw new IOException("Dimensions exceed limit");
				if ("image/png".equals(mediaType)) verifyPng(data);
				else if (data.length < 2 || data[data.length - 2] != (byte) 0xff || data[data.length - 1] != (byte) 0xd9) throw new IOException("Incomplete JPEG");
				reader.addIIOReadWarningListener((source, warning) -> { throw new IllegalArgumentException("Damaged image"); });
				reader.read(0);
			} finally { reader.dispose(); }
		}
	}
	private static void verifyPng(byte[] data) throws IOException {
		var chunks = ByteBuffer.wrap(data);
		chunks.position(8);
		while (chunks.remaining() >= 12) {
			int size = chunks.getInt();
			if (size < 0 || size > chunks.remaining() - 8) throw new IOException("Invalid PNG chunk");
			int start = chunks.position();
			int type = chunks.getInt();
			var crc = new CRC32();
			crc.update(data, start, size + 4);
			chunks.position(chunks.position() + size);
			if (chunks.getInt() != (int) crc.getValue()) throw new IOException("Damaged PNG chunk");
			if (type == 0x49454e44 && size == 0 && !chunks.hasRemaining()) return;
		}
		throw new IOException("Incomplete PNG");
	}
}
