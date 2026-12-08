/*
 * Copyright (c) 2026 Contributors to the Eclipse Foundation.
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *   Data In Motion Consulting - initial implementation
 */
package org.eclipse.fennec.odata.protocol.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The constants are the published statement of what this server implements (#162), so what is
 * tested here are the invariants BETWEEN them — the ones a later version bump can break
 * silently: every supported version has a specification IRI, the annotation string is the
 * supported list, and the maximum is in the list.
 */
@DisplayName("#162: the published protocol facts agree with each other")
public class ODataVersionsTest {

	@Test
	@DisplayName("every supported version has exactly one specification IRI, in the same order")
	void specificationsLineUpWithVersions() {
		assertEquals(ODataVersions.SUPPORTED.size(), ODataVersions.SPECIFICATIONS.size());
		for (int i = 0; i < ODataVersions.SUPPORTED.size(); i++) {
			String version = ODataVersions.SUPPORTED.get(i);
			assertEquals(ODataVersions.SPECIFICATIONS.get(i),
					ODataVersions.specification(version).orElseThrow(),
					"specification IRI of " + version);
		}
		assertEquals(List.copyOf(ODataVersions.SPECIFICATIONS).size(),
				ODataVersions.SPECIFICATIONS.stream().distinct().count(),
				"no two versions share an IRI");
	}

	@Test
	@DisplayName("the Core.ODataVersions annotation IS the supported list, space-separated")
	void annotationMatchesTheSupportedList() {
		assertEquals(String.join(" ", ODataVersions.SUPPORTED), ODataVersions.VERSIONS_ANNOTATION);
	}

	@Test
	@DisplayName("the negotiated maximum is itself supported, and it is the highest")
	void maximumIsSupported() {
		assertTrue(ODataVersions.supports(ODataVersions.MAXIMUM));
		assertEquals(ODataVersions.SUPPORTED.get(ODataVersions.SUPPORTED.size() - 1),
				ODataVersions.MAXIMUM, "SUPPORTED is ordered oldest first");
	}

	@Test
	@DisplayName("the conformance level and its enumeration member do not drift apart")
	void conformanceLevelMatchesItsEnumMember() {
		assertTrue(ODataVersions.CONFORMANCE_LEVEL_ENUM_MEMBER
				.endsWith("/" + ODataVersions.CONFORMANCE_LEVEL));
		assertTrue(ODataVersions.CONFORMANCE_LEVEL_ENUM_MEMBER
				.startsWith(ODataVersions.CONFORMANCE_LEVEL_TERM + "Type/"),
				"the enum member is the term's own type: "
						+ ODataVersions.CONFORMANCE_LEVEL_ENUM_MEMBER);
	}

	@Test
	@DisplayName("supports/specification tolerate a received header value, refuse the unknown")
	void lookupsAreDefensive() {
		assertTrue(ODataVersions.supports(" 4.01 "), "a header value may carry whitespace");
		assertEquals(ODataVersions.SPECIFICATION_V4_01,
				ODataVersions.specification(" 4.01 ").orElseThrow());
		assertFalse(ODataVersions.supports("4.02"));
		assertFalse(ODataVersions.supports("3.0"));
		assertFalse(ODataVersions.supports(null));
		assertTrue(ODataVersions.specification("4.02").isEmpty());
		assertTrue(ODataVersions.specification(null).isEmpty());
	}

	@Test
	@DisplayName("the published lists are immutable: a consumer cannot rewrite the facts")
	void publishedListsAreImmutable() {
		assertSame(ODataVersions.SUPPORTED, List.copyOf(ODataVersions.SUPPORTED));
		assertSame(ODataVersions.SPECIFICATIONS, List.copyOf(ODataVersions.SPECIFICATIONS));
	}

	// --- #164: a configuration can replace the properties, and must not do so silently ---

	/** The component properties of a root that nobody reconfigured. */
	private static Map<String, Object> published() {
		Map<String, Object> properties = new HashMap<>();
		properties.put(ODataVersions.VERSIONS_PROPERTY,
				ODataVersions.SUPPORTED.toArray(new String[0]));
		properties.put(ODataVersions.CONFORMS_TO_PROPERTY,
				ODataVersions.SPECIFICATIONS.toArray(new String[0]));
		properties.put(ODataVersions.CONFORMANCE_LEVEL_PROPERTY, ODataVersions.CONFORMANCE_LEVEL);
		return properties;
	}

	@Test
	@DisplayName("#164: the untouched component properties of a root are not an override")
	void publishedPropertiesAreNotAnOverride() {
		assertEquals(List.of(), ODataVersions.overrides(published()));
		assertEquals(List.of(), ODataVersions.overrides(Map.of()), "nothing published, nothing to contradict");
		assertEquals(List.of(), ODataVersions.overrides(null));
	}

	@Test
	@DisplayName("#164: a configuration that drops a version is reported, with both values")
	void aNarrowedVersionListIsReported() {
		Map<String, Object> properties = published();
		properties.put(ODataVersions.VERSIONS_PROPERTY, new String[] { "4.0" });

		List<ODataVersions.FactOverride> overrides = ODataVersions.overrides(properties);
		assertEquals(1, overrides.size(), "only the contradicted property is reported");
		ODataVersions.FactOverride override = overrides.get(0);
		assertEquals(ODataVersions.VERSIONS_PROPERTY, override.property());
		assertEquals(List.of("4.0"), override.configured());
		assertEquals(ODataVersions.SUPPORTED, override.published());

		String message = override.describe();
		assertTrue(message.contains(ODataVersions.VERSIONS_PROPERTY), message);
		assertTrue(message.contains("[4.0]") && message.contains("[4.0, 4.01]"),
				"names what it now says AND what the server implements: " + message);
	}

	@Test
	@DisplayName("#164: a foreign conformsTo and a wrong conformance level are both reported")
	void everyContradictedPropertyIsReported() {
		Map<String, Object> properties = published();
		properties.put(ODataVersions.CONFORMS_TO_PROPERTY,
				new String[] { "https://example.invalid/not-odata" });
		properties.put(ODataVersions.CONFORMANCE_LEVEL_PROPERTY, "Minimal");

		List<String> reported = ODataVersions.overrides(properties).stream()
				.map(ODataVersions.FactOverride::property).toList();
		assertEquals(List.of(ODataVersions.CONFORMS_TO_PROPERTY,
				ODataVersions.CONFORMANCE_LEVEL_PROPERTY), reported,
				"both, in a fixed order so a root's warnings do not shuffle");
	}

	@Test
	@DisplayName("#164: restating a fact in another shape is not an override")
	void anEquivalentShapeIsNotAnOverride() {
		Map<String, Object> single = published();
		single.put(ODataVersions.VERSIONS_PROPERTY, "4.0 4.01");
		assertEquals(List.of(), ODataVersions.overrides(single), "one space-separated string");

		Map<String, Object> commas = published();
		commas.put(ODataVersions.VERSIONS_PROPERTY, "4.0,4.01");
		assertEquals(List.of(), ODataVersions.overrides(commas), "one comma-separated string");

		Map<String, Object> collection = published();
		collection.put(ODataVersions.CONFORMS_TO_PROPERTY, ODataVersions.SPECIFICATIONS);
		assertEquals(List.of(), ODataVersions.overrides(collection), "a Collection, not an array");
	}

	@Test
	@DisplayName("#164: an emptied property contradicts the facts and is reported")
	void anEmptiedPropertyIsAnOverride() {
		Map<String, Object> properties = published();
		properties.put(ODataVersions.VERSIONS_PROPERTY, new String[0]);
		assertEquals(1, ODataVersions.overrides(properties).size());

		properties = published();
		properties.put(ODataVersions.CONFORMANCE_LEVEL_PROPERTY, "   ");
		assertEquals(1, ODataVersions.overrides(properties).size());
	}

	@Test
	@DisplayName("#164: a reported override cannot be mutated through its lists")
	void reportedOverridesAreImmutable() {
		Map<String, Object> properties = published();
		properties.put(ODataVersions.VERSIONS_PROPERTY, new String[] { "4.0" });
		ODataVersions.FactOverride override = ODataVersions.overrides(properties).get(0);
		assertThrows(UnsupportedOperationException.class, () -> override.configured().clear());
		assertThrows(UnsupportedOperationException.class, () -> override.published().clear());
	}
}
