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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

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
}
