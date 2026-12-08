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

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What this server implements, as a fact an in-process consumer can read (#162): the OData
 * protocol versions, the canonical OASIS specification IRI of each, and the conformance level
 * claimed in {@code $metadata}.
 *
 * <p>This is the single source of truth. The runtime negotiates {@code OData-Version} /
 * {@code OData-MaxVersion} ([OData-Protocol] 8.1.5/8.2.6) and writes the
 * {@code Org.OData.Core.V1.ODataVersions} and {@code Org.OData.Capabilities.V1.ConformanceLevel}
 * container annotations ([OData-CSDL] 14, [OData-Protocol] 13.1.2) from these constants — so a
 * consumer that states them (a DCAT catalogue entry's {@code dct:conformsTo}, say) cannot go
 * stale behind the implementation.
 *
 * <p>The same facts are published as service properties on every OData servlet registration
 * ({@link #VERSIONS_PROPERTY}, {@link #CONFORMS_TO_PROPERTY},
 * {@link #CONFORMANCE_LEVEL_PROPERTY}), for a consumer that wants them per service root and
 * without a package dependency. Note that component properties sit BELOW Configuration Admin in
 * the component-property precedence ([OSGi Cmpn] 112.6), so a configuration for the servlet's
 * PID can in principle override them; nothing in this server does.
 *
 * <p>Specification IRIs are the OASIS <em>latest version</em> URIs, which stay valid across
 * errata — the stable thing to put in a catalogue.
 */
public final class ODataVersions {

	/** OData protocol version 4.0 ([OData-Protocol] v4.0). */
	public static final String V4_0 = "4.0";

	/** OData protocol version 4.01 ([OData-Protocol] v4.01). */
	public static final String V4_01 = "4.01";

	/** Every protocol version this server implements, oldest first. */
	public static final List<String> SUPPORTED = List.of(V4_0, V4_01);

	/**
	 * The highest version implemented — the {@code OData-Version} of a response unless the client
	 * pins a lower {@code OData-MaxVersion} ([OData-Protocol] 8.1.5).
	 */
	public static final String MAXIMUM = V4_01;

	/** Canonical OASIS specification IRI for {@link #V4_0}. */
	public static final String SPECIFICATION_V4_0 =
			"https://docs.oasis-open.org/odata/odata/v4.0/odata-v4.0-part1-protocol.html";

	/** Canonical OASIS specification IRI for {@link #V4_01}. */
	public static final String SPECIFICATION_V4_01 =
			"https://docs.oasis-open.org/odata/odata/v4.01/odata-v4.01-part1-protocol.html";

	/** The specification IRIs of {@link #SUPPORTED}, in the same order. */
	public static final List<String> SPECIFICATIONS =
			List.of(SPECIFICATION_V4_0, SPECIFICATION_V4_01);

	/**
	 * The conformance level this server claims ([OData-Protocol] 13): every 4.0 and 4.01
	 * {@code Advanced} MUST is implemented and clause-audited.
	 */
	public static final String CONFORMANCE_LEVEL = "Advanced";

	/**
	 * Value of the {@code Org.OData.Core.V1.ODataVersions} annotation: {@link #SUPPORTED},
	 * space-separated ([OData-Protocol] 13.1.2 SHOULD).
	 */
	public static final String VERSIONS_ANNOTATION = V4_0 + " " + V4_01;

	/** Term of the container annotation carrying {@link #VERSIONS_ANNOTATION}. */
	public static final String VERSIONS_TERM = "Org.OData.Core.V1.ODataVersions";

	/** Term of the container annotation carrying {@link #CONFORMANCE_LEVEL}. */
	public static final String CONFORMANCE_LEVEL_TERM =
			"Org.OData.Capabilities.V1.ConformanceLevel";

	/** Enumeration member written for {@link #CONFORMANCE_LEVEL}. */
	public static final String CONFORMANCE_LEVEL_ENUM_MEMBER =
			"Org.OData.Capabilities.V1.ConformanceLevelType/" + CONFORMANCE_LEVEL;

	/** Service property of an OData servlet registration: {@link #SUPPORTED} as a {@code String[]}. */
	public static final String VERSIONS_PROPERTY = "odata.versions";

	/**
	 * Service property of an OData servlet registration: {@link #SPECIFICATIONS} as a
	 * {@code String[]}, ready for {@code dct:conformsTo}.
	 */
	public static final String CONFORMS_TO_PROPERTY = "odata.conforms.to";

	/** Service property of an OData servlet registration: {@link #CONFORMANCE_LEVEL}. */
	public static final String CONFORMANCE_LEVEL_PROPERTY = "odata.conformance.level";

	private static final Map<String, String> BY_VERSION =
			Map.of(V4_0, SPECIFICATION_V4_0, V4_01, SPECIFICATION_V4_01);

	private ODataVersions() {
	}

	/**
	 * Whether this server implements the given protocol version. Surrounding whitespace is
	 * tolerated, as in a received header value; {@code null} is not supported.
	 *
	 * @param version the version, e.g. {@code "4.01"}
	 * @return true when the version is one of {@link #SUPPORTED}
	 */
	public static boolean supports(String version) {
		return version != null && SUPPORTED.contains(version.trim());
	}

	/**
	 * The canonical OASIS specification IRI of a supported version.
	 *
	 * @param version the version, e.g. {@code "4.01"}
	 * @return the IRI, or empty when this server does not implement that version
	 */
	public static Optional<String> specification(String version) {
		return version == null ? Optional.empty()
				: Optional.ofNullable(BY_VERSION.get(version.trim()));
	}
}
