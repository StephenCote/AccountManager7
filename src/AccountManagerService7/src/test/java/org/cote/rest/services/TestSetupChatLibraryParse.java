package org.cote.rest.services;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

/// Setup.parseChatLibrary: the transport mapping of the optional `chatLibrary` block of POST /rest/setup/.
/// Validation itself is SetupUtil.validateChatLibrary (Objects7 TestSetupInitialChatLibrary).
public class TestSetupChatLibraryParse {

	private static Map<String, Object> body(Object chat) {
		Map<String, Object> b = new LinkedHashMap<>();
		b.put("credential", "eA==");
		if(chat != null) {
			b.put("chatLibrary", chat);
		}
		return b;
	}

	private static Map<String, Object> chat(Object url, Object model, Object type) {
		Map<String, Object> c = new LinkedHashMap<>();
		c.put("serverUrl", url);
		c.put("model", model);
		c.put("serviceType", type);
		return c;
	}

	@Test
	public void absentOrMalformedBlockIsSkipped() {
		assertNull(Setup.parseChatLibrary(null));
		assertNull(Setup.parseChatLibrary(body(null)));
		assertNull(Setup.parseChatLibrary(body("http://h:11434")));
		assertNull("neither URL nor model = skipped step", Setup.parseChatLibrary(body(chat(" ", "", "ollama"))));
	}

	@Test
	public void valuesAreTrimmedAndBlankBecomesNull() {
		assertArrayEquals(new String[] {"http://h:11434", "qwen3:8b", "ollama"},
			Setup.parseChatLibrary(body(chat(" http://h:11434 ", "qwen3:8b ", " ollama"))));
		assertArrayEquals(new String[] {"http://h:11434", null, null},
			Setup.parseChatLibrary(body(chat("http://h:11434", "  ", null))));
	}
}
