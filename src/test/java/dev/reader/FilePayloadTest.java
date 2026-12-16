package dev.reader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class FilePayloadTest {
	@Test
	void validatesImageFormatDimensionsAndCompletePayload() throws Exception {
		for (String format : new String[]{"jpeg", "png"}) {
			var output = new ByteArrayOutputStream();
			ImageIO.write(new BufferedImage(12, 5, BufferedImage.TYPE_INT_RGB), format, output);
			byte[] image = output.toByteArray();
			String type = "image/" + format;
			assertArrayEquals(image, read(image, type, 12));
			assertThrows(ResponseStatusException.class, () -> read(image, type, 11));
			assertThrows(ResponseStatusException.class, () -> read(image, "application/pdf", 12));
			assertThrows(ResponseStatusException.class, () -> read(Arrays.copyOf(image, image.length - 2), type, 12));
		}
	}
	@Test
	void verifiesPdfStructure() throws Exception {
		try (var pdf = new PDDocument(); var output = new ByteArrayOutputStream()) {
			pdf.addPage(new PDPage());
			pdf.save(output);
			byte[] bytes = output.toByteArray();
			assertArrayEquals(bytes, read(bytes, "application/pdf", 0));
			assertThrows(ResponseStatusException.class, () -> read(Arrays.copyOf(bytes, 16), "application/pdf", 0));
			assertThrows(ResponseStatusException.class, () -> read(bytes, "image/png", 512));
		}
	}
	private byte[] read(byte[] bytes, String type, int limit) throws Exception {
		var file = new FileCatalog.Metadata(UUID.randomUUID(), "IMAGE", type, bytes.length, FilePayload.sha256(bytes), null, null, "FINALIZING");
		return FilePayload.read(new ByteArrayInputStream(bytes), file, limit);
	}
}
