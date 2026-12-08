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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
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

	/** The published facts, keyed by the service property that carries each (#164). */
	private static final Map<String, List<String>> PUBLISHED = Map.of(
			VERSIONS_PROPERTY, SUPPORTED,
			CONFORMS_TO_PROPERTY, SPECIFICATIONS,
			CONFORMANCE_LEVEL_PROPERTY, List.of(CONFORMANCE_LEVEL));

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

	/**
	 * A published fact that a service root's component properties no longer state correctly,
	 * because a configuration replaced the property (#164).
	 *
	 * @param property   the service property, one of {@link #VERSIONS_PROPERTY},
	 *                   {@link #CONFORMS_TO_PROPERTY}, {@link #CONFORMANCE_LEVEL_PROPERTY}
	 * @param configured what the component properties now say, normalized
	 * @param published  what the server actually implements
	 */
	public record FactOverride(String property, List<String> configured, List<String> published) {

		public FactOverride {
			configured = List.copyOf(configured);
			published = List.copyOf(published);
		}

		/**
		 * The warning to log, written once here so every server that publishes these properties
		 * says the same thing.
		 *
		 * @return a self-contained, actionable sentence naming both values
		 */
		public String describe() {
			return "configuration overrides the service property '" + property + "': it now says "
					+ configured + ", but this server implements " + published
					+ " on the wire and in $metadata. A configuration replaces a component"
					+ " property ([OSGi Cmpn] 112.6) without changing what the server does, so"
					+ " consumers reading it from the service registry are told something untrue."
					+ " Remove '" + property + "' from the service root's configuration and set it"
					+ " on the consuming side instead.";
		}
	}

	/**
	 * Finds the published facts that the given component properties contradict (#164).
	 *
	 * <p>Configuration Admin outranks component properties ([OSGi Cmpn] 112.6), so a server
	 * cannot refuse such an override — but it need not accept it silently. A root passes the
	 * properties map its activate method receives; the result is what to warn about.
	 *
	 * <p>A value is read leniently: a {@code String[]}, a {@code Collection}, or one string
	 * holding several comma- or whitespace-separated items all compare equal to the same list,
	 * so restating a fact in another shape is not reported. A property that is ABSENT is not an
	 * override — it means the root never published it, which is visible to the consumer as a
	 * missing property rather than as a false one.
	 *
	 * @param componentProperties the component properties of a service root, may be {@code null}
	 * @return the contradicted facts, empty when the properties agree with this class
	 */
	public static List<FactOverride> overrides(Map<String, ?> componentProperties) {
		if (componentProperties == null) {
			return List.of();
		}
		List<FactOverride> overrides = new ArrayList<>();
		// iterated in a fixed order, so the warnings of a root do not shuffle between restarts
		for (String property : List.of(VERSIONS_PROPERTY, CONFORMS_TO_PROPERTY,
				CONFORMANCE_LEVEL_PROPERTY)) {
			Object value = componentProperties.get(property);
			if (value == null) {
				continue;
			}
			List<String> configured = items(value);
			List<String> published = PUBLISHED.get(property);
			if (!published.equals(configured)) {
				overrides.add(new FactOverride(property, configured, published));
			}
		}
		return List.copyOf(overrides);
	}

	/** Normalizes a service-property value to the list of items it names. */
	private static List<String> items(Object value) {
		Collection<?> raw = value instanceof Collection<?> collection ? collection
				: value instanceof Object[] array ? Arrays.asList(array)
				: List.of(value);
		List<String> items = new ArrayList<>();
		for (Object item : raw) {
			if (item == null) {
				continue;
			}
			for (String token : String.valueOf(item).split("[,\\s]+")) {
				if (!token.isBlank()) {
					items.add(token.trim());
				}
			}
		}
		return items;
	}
}
