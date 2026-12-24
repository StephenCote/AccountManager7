package org.cote.accountmanager.objects.tests;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/// Declares the deployment services (ServerConfigUtil.SERVICE_NAMES: llm, sd, face, tag, voice.tts,
/// voice.stt, embedding) a test needs. On a method it applies to that test; on a class, to every test in
/// it (method and class values are combined). BaseTest checks them after IO is open and SKIPS the test
/// with a `[SERVICE-GATE] name=off` reason when any is off — see ServiceTestGate.
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RequiresService {
	String[] value();
}
