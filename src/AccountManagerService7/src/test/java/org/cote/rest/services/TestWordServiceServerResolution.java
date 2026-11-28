package org.cote.rest.services;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Unit tests for {@code WordService.resolveWordServer(String)} - how the {@code word.server}
 * init-param becomes the wordScore.py base URL.
 *
 * <p>Before 2026-11-28 the URL was hardcoded to {@code http://localhost:8004}. That is only right
 * when Tomcat and wordScore.py share a host (the old DGX systemd layout); inside the am7 container
 * {@code localhost} is the container itself. docker/entrypoint.sh now renders WORD_SERVER into
 * web.xml. An unset or blank param must keep the historical default so a host-Tomcat web.xml
 * without the param behaves exactly as before.
 *
 * <p>Pure static method: no Tomcat, no DB, no HTTP. The live path (am7 container -> wordscore
 * container) is exercised separately against the Docker stack.
 */
public class TestWordServiceServerResolution {

	@Test
	public void unsetParamKeepsHistoricalLocalhostDefault() {
		assertEquals("http://localhost:8004", WordService.resolveWordServer(null));
	}

	@Test
	public void blankParamKeepsHistoricalLocalhostDefault() {
		// envsubst renders an unset WORD_SERVER as an empty <param-value/>
		assertEquals("http://localhost:8004", WordService.resolveWordServer(""));
		assertEquals("http://localhost:8004", WordService.resolveWordServer("   "));
	}

	@Test
	public void configuredValueIsUsed() {
		assertEquals("http://192.168.1.42:8004", WordService.resolveWordServer("http://192.168.1.42:8004"));
		assertEquals("http://wordscore:8004", WordService.resolveWordServer(" http://wordscore:8004 "));
	}

	@Test
	public void trailingSlashesAreStrippedSoTheApiPathHasOneSeparator() {
		// postWordRequest appends "/score"; "http://h:8004/" would otherwise yield "//score"
		assertEquals("http://wordscore:8004", WordService.resolveWordServer("http://wordscore:8004/"));
		assertEquals("http://wordscore:8004", WordService.resolveWordServer("http://wordscore:8004//"));
	}
}
