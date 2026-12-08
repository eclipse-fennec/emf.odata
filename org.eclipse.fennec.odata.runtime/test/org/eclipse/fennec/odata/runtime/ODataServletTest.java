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
package org.eclipse.fennec.odata.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.eclipse.emf.ecore.EAnnotation;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.fennec.codec.util.MetadataServiceFactory;
import org.eclipse.fennec.emf.osgi.helper.EcoreHelper;
import org.eclipse.fennec.m2x.model.ocl.OclExpression;
import org.eclipse.fennec.m2x.model.ocl.OperationCallExp;
import org.eclipse.fennec.m2x.model.ocl.PropertyCallExp;
import org.eclipse.fennec.m2x.model.ocl.StringLiteralExp;
import org.eclipse.fennec.emf.osgi.metadata.MetadataWhiteboard;
import org.eclipse.fennec.odata.persistence.api.ApplySupport;
import org.eclipse.fennec.odata.persistence.api.ApplySupport.Rollup;
import org.eclipse.fennec.odata.persistence.api.DeltaGoneException;
import org.eclipse.fennec.odata.persistence.api.DeltaService;
import org.eclipse.fennec.odata.persistence.api.EntityQuery;
import org.eclipse.fennec.odata.persistence.api.QueryResult;
import org.eclipse.fennec.odata.persistence.api.QueryService;
import org.eclipse.fennec.odata.persistence.api.WriteConflictException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import org.eclipse.fennec.odata.csdl.ODataAnnotationConstants;
import org.eclipse.fennec.odata.persistence.api.MediaService;
import org.eclipse.fennec.odata.persistence.api.WriteService;
import org.eclipse.fennec.odata.operation.api.ODataOperationHandler;
import org.eclipse.fennec.odata.protocol.api.ODataVersions;
import org.eclipse.fennec.odata.ocl.evaluator.OclEvaluator;
import org.eclipse.fennec.odata.query.OrderBySegment;
import org.eclipse.fennec.odata.wire.api.ControlNames;
import org.eclipse.fennec.odata.wire.api.JsonTextHandler;
import org.eclipse.fennec.odata.wire.api.ServiceRoot;
import org.eclipse.fennec.odata.wire.api.OperandKind;
import org.eclipse.fennec.odata.wire.api.WireCondition;
import org.eclipse.fennec.odata.wire.api.WireOperator;
import org.eclipse.fennec.odata.wire.api.WireProfile;
import org.eclipse.fennec.odata.wire.api.WirePropertyHandler;
import org.eclipse.fennec.odata.wire.mapping.ClassMapping;
import org.eclipse.fennec.odata.wire.mapping.WireMapping;
import org.eclipse.fennec.odata.wire.mapping.WireMappingFactory;
import org.eclipse.fennec.odata.wire.mapping.WireProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Servlet-level tests with a strong destructive focus (mocked HTTP plumbing): the error
 * contract (400/404/405/500 as OData error JSON, sanitized — no stack traces, no exception
 * class names) and the resource-exhaustion limits (expression length, parenthesis nesting,
 * enforced $top ceiling) — injection-style input must die at the parser, never reach a backend.
 */
@DisplayName("ODataServlet error contract + limits")
class ODataServletTest {

	private EcoreHelper ecoreHelper;
	private EPackage pkg;
	private EClass productClass;

	private ODataServlet servlet;
	/** The service root the mocked requests arrive under (the whiteboard pattern minus "/*"). */
	private String servletRoot = "/odata";
	private final AtomicReference<EntityQuery> lastQuery = new AtomicReference<>();
	private final AtomicReference<RuntimeException> backendFailure = new AtomicReference<>();
	private final AtomicReference<CountDownLatch> backendGate = new AtomicReference<>();
	private List<EObject> backendResult = List.of();
	private EObject singletonResult;
	private List<Map<String, Object>> applyResult = List.of();
	private boolean applySupported = true;
	private ApplySupport fixtureApplySupport = ApplySupport.NONE;
	private final AtomicReference<org.eclipse.fennec.odata.persistence.api.ApplyQuery> lastApplyQuery =
			new AtomicReference<>();
	private final AtomicReference<EObject> lastWritePayload = new AtomicReference<>();
	private final AtomicReference<String> lastWriteKey = new AtomicReference<>();
	private final AtomicReference<Boolean> lastReplace = new AtomicReference<>();
	private boolean writeSupported = true;
	private boolean writeConflict = false;
	private boolean upsertCreates = false;
	private boolean deleteFound = true;
	private boolean unlinkFound = true;
	private final AtomicReference<String> lastLink = new AtomicReference<>();
	private final List<String> linkCalls = new java.util.concurrent.CopyOnWriteArrayList<>();
	private final AtomicReference<String> lastUnlink = new AtomicReference<>();
	private final AtomicReference<EObject> lastRelated = new AtomicReference<>();

	@BeforeEach
	void setUp() throws Exception {
		ecoreHelper = new EcoreHelper();
		pkg = ecoreHelper.loadEcore(findResource("testdata/webshop.ecore",
				"org.eclipse.fennec.odata.runtime/testdata/webshop.ecore"));
		productClass = EcoreHelper.getEClass(pkg, "Product");
		servletRoot = "/odata";

		servlet = new ODataServlet();
		servlet.activate(Map.of("odata.max.top", "50",
				"odata.max.expression.length", "128", "odata.max.nesting.depth", "8",
				"odata.max.body.size", "256"));
		servlet.addEPackage(pkg);
		MetadataWhiteboard metadataService = MetadataServiceFactory.create();
		metadataService.registerPackage(pkg);
		servlet.setMetadataService(metadataService);
		servlet.addQueryService(new QueryService() {
			@Override
			public boolean supports(EClass entityType) {
				return entityType == productClass;
			}

			@Override
			public QueryResult execute(EntityQuery query) {
				lastQuery.set(query);
				CountDownLatch gate = backendGate.get();
				if (gate != null) {
					try {
						gate.await(); // holds an async worker in "running" for the monitor tests
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new RuntimeException(e);
					}
				}
				if (backendFailure.get() != null) {
					throw backendFailure.get();
				}
				List<EObject> entities = query.castType() == null ? backendResult
						: backendResult.stream().filter(query.castType()::isInstance).toList();
				return new QueryResult(entities, query.count() ? entities.size() : -1);
			}

			@Override
			public org.eclipse.fennec.odata.persistence.api.ApplyResult executeApply(
					org.eclipse.fennec.odata.persistence.api.ApplyQuery query) {
				lastApplyQuery.set(query);
				if (!applySupported) {
					throw new UnsupportedOperationException();
				}
				return new org.eclipse.fennec.odata.persistence.api.ApplyResult(applyResult,
						query.count() ? applyResult.size() : -1);
			}

			@Override
			public ApplySupport applySupport() {
				return fixtureApplySupport;
			}

			@Override
			public Optional<EObject> singleton(EClass type, String name) {
				return Optional.ofNullable(singletonResult);
			}
		});
		servlet.addWriteService(new WriteService() {
			@Override
			public boolean supports(EClass entityType) {
				return writeSupported && (entityType == productClass || writeTypes.contains(entityType));
			}

			@Override
			public EObject create(EClass entityType, EObject entity) {
				if (writeConflict) {
					throw new WriteConflictException("an entity with this key already exists");
				}
				lastWritePayload.set(entity);
				generateKey(entity);
				created.add(entity);
				return entity;
			}

			@Override
			public WriteResult update(EClass entityType, String rawKey, EObject payload,
					boolean replace) {
				lastWritePayload.set(payload);
				lastWriteKey.set(rawKey);
				lastReplace.set(replace);
				return new WriteResult(payload, upsertCreates);
			}

			@Override
			public WriteResult update(EClass entityType, Map<String, String> namedKeys,
					EObject payload, boolean replace) {
				lastWriteKey.set(String.valueOf(namedKeys));
				lastReplace.set(replace);
				return new WriteResult(payload, false);
			}

			@Override
			public boolean delete(EClass entityType, Map<String, String> namedKeys) {
				lastWriteKey.set(String.valueOf(namedKeys));
				return true;
			}

			@Override
			public boolean delete(EClass entityType, String rawKey) {
				lastWriteKey.set(rawKey);
				return deleteFound;
			}

			@Override
			public EObject createRelated(EClass entityType, String rawKey, String navigation,
					EObject child) {
				lastRelated.set(child);
				lastWriteKey.set(rawKey);
				generateKey(child);
				EStructuralFeature childId = child.eClass().getEStructuralFeature("id");
				if (childId != null) {
					linkCalls.add(rawKey + "→" + navigation + "+" + child.eGet(childId));
				}
				return child;
			}

			@Override
			public void link(EClass entityType, String rawKey, String navigation,
					String targetRawKey) {
				lastLink.set(navigation + ":" + targetRawKey);
				linkCalls.add(rawKey + "→" + navigation + ":" + targetRawKey);
			}

			@Override
			public boolean unlink(EClass entityType, String rawKey, String navigation,
					String targetRawKey) {
				lastUnlink.set(navigation + ":" + targetRawKey);
				return unlinkFound;
			}
		});
	}

	/** Further types the test write backend accepts (deep insert targets, #117). */
	private final Set<EClass> writeTypes = new HashSet<>();
	/** Everything the test write backend created, in order. */
	private final List<EObject> created = new CopyOnWriteArrayList<>();
	private int generatedKeys;

	/** A store-generated key for an entity created without one (as STA servers do). */
	private void generateKey(EObject entity) {
		EStructuralFeature id = entity.eClass().getEStructuralFeature("id");
		if (id != null && !entity.eIsSet(id)) {
			entity.eSet(id, "g" + ++generatedKeys);
		}
	}

	@AfterEach
	void tearDown() {
		ecoreHelper.releaseAll();
	}

	/** Re-binds a package whose annotations were changed after binding (DS would re-bind on re-registration). */
	private void rebind(EPackage ePackage) {
		servlet.removeEPackage(ePackage);
		servlet.addEPackage(ePackage);
	}

	private record Response(int status, String body, Map<String, String> headers) {
	}

	private Response get(String path, Map<String, String> parameters) throws Exception {
		return call("GET", path, parameters, null);
	}

	private Response call(String method, String path, Map<String, String> parameters) throws Exception {
		return call(method, path, parameters, null);
	}

	private Response call(String method, String path, Map<String, String> parameters, String accept)
			throws Exception {
		return call(method, path, parameters, accept, null);
	}

	private Response call(String method, String path, Map<String, String> parameters, String accept,
			String maxVersion) throws Exception {
		return call(method, path, parameters, accept, maxVersion, Map.of());
	}

	/** A write call carrying a JSON body (or another content type for the 415 case). */
	private Response callWrite(String method, String path, String body, String contentType)
			throws Exception {
		return call(method, path, Map.of(), null, null, Map.of(), body, contentType);
	}

	/** {@link #callWrite} with extra request headers (If-Match) and query parameters ($id). */
	private Response callWrite(String method, String path, Map<String, String> parameters,
			String body, String contentType, Map<String, String> headers) throws Exception {
		return call(method, path, parameters, null, null, headers, body, contentType);
	}

	private Response call(String method, String path, Map<String, String> parameters, String accept,
			String maxVersion, Map<String, String> requestHeaders) throws Exception {
		return call(method, path, parameters, accept, maxVersion, requestHeaders, null, null);
	}

	private Response call(String method, String path, Map<String, String> parameters, String accept,
			String maxVersion, Map<String, String> requestHeaders, String payload, String contentType)
			throws Exception {
		HttpServletRequest request = mock(HttpServletRequest.class);
		when(request.getMethod()).thenReturn(method);
		when(request.getPathInfo()).thenReturn(path);
		when(request.getContentType()).thenReturn(contentType);
		if (payload != null) {
			when(request.getInputStream()).thenReturn(
					servletInputStream(payload.getBytes(StandardCharsets.UTF_8)));
		}
		when(request.getHeader("Accept")).thenReturn(accept);
		when(request.getHeader("OData-MaxVersion")).thenReturn(maxVersion);
		requestHeaders.forEach((name, value) -> when(request.getHeader(name)).thenReturn(value));
		when(request.getRequestURI()).thenReturn(servletRoot + path);
		when(request.getParameterNames())
				.thenAnswer(i -> java.util.Collections.enumeration(parameters.keySet()));
		java.util.Map<String, String[]> parameterMap = new HashMap<>();
		parameters.forEach((key, value) -> parameterMap.put(key, new String[] { value }));
		when(request.getParameterMap()).thenReturn(parameterMap);
		parameters.forEach((key, value) -> when(request.getParameter(key)).thenReturn(value));

		HttpServletResponse response = mock(HttpServletResponse.class);
		StringWriter body = new StringWriter();
		when(response.getWriter()).thenReturn(new PrintWriter(body, true));
		// binary responses (media streams) go through the output stream — mirror into the writer
		when(response.getOutputStream()).thenReturn(new jakarta.servlet.ServletOutputStream() {
			@Override
			public void write(int b) {
				body.write(b);
			}

			@Override
			public boolean isReady() {
				return true;
			}

			@Override
			public void setWriteListener(jakarta.servlet.WriteListener listener) {
			}
		});
		AtomicInteger status = new AtomicInteger(200);
		doAnswer(invocation -> {
			status.set(invocation.getArgument(0));
			return null;
		}).when(response).setStatus(anyInt());
		Map<String, String> headers = new HashMap<>();
		doAnswer(invocation -> {
			headers.put(invocation.getArgument(0), invocation.getArgument(1));
			return null;
		}).when(response).setHeader(org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyString());
		doAnswer(invocation -> {
			headers.put("Content-Type", invocation.getArgument(0));
			return null;
		}).when(response).setContentType(org.mockito.ArgumentMatchers.anyString());

		servlet.service(request, response);
		return new Response(status.get(), body.toString(), headers);
	}

	private static jakarta.servlet.ServletInputStream servletInputStream(byte[] data) {
		java.io.ByteArrayInputStream bytes = new java.io.ByteArrayInputStream(data);
		return new jakarta.servlet.ServletInputStream() {
			@Override
			public int read() {
				return bytes.read();
			}

			@Override
			public boolean isFinished() {
				return bytes.available() == 0;
			}

			@Override
			public boolean isReady() {
				return true;
			}

			@Override
			public void setReadListener(jakarta.servlet.ReadListener listener) {
			}
		};
	}

	@Test
	@DisplayName("happy path: filter reaches the backend as typed IR, response is OData JSON")
	void happyPath() throws Exception {
		EObject milk = pkg.getEFactoryInstance().create(productClass);
		milk.eSet(productClass.getEStructuralFeature("id"), "p1");
		milk.eSet(productClass.getEStructuralFeature("name"), "Milk");
		milk.eSet(productClass.getEStructuralFeature("price"), new BigDecimal("1.20"));
		backendResult = List.of(milk);

		Response response = get("/Product", Map.of("$filter", "price lt 3.00", "$count", "true"));

		assertEquals(200, response.status());
		assertEquals("4.01", response.headers().get("OData-Version"),
				"4.01 without a client OData-MaxVersion pin (8.1.5)");
		assertTrue(response.body().contains("\"@odata.context\""), response.body());
		assertTrue(response.body().contains("\"@odata.count\":1"), response.body());
		assertTrue(response.body().contains("\"Milk\""), response.body());
		assertFalse(response.body().contains("@odata.type"),
				"odata.metadata=minimal omits computable control information ([OData-JSON] 4.5.8)");
		assertFalse(response.body().contains("@odata.id"),
				"the id is computable from context URL + key property");
		assertTrue(response.body().contains("\"id\":\"p1\""), "the key PROPERTY itself stays");
		assertEquals("<", ((OperationCallExp) lastQuery.get().filter()).getName(),
				"typed OCL IR reached the backend");
	}

	@Test
	@DisplayName("service document and $metadata answer")
	void documents() throws Exception {
		Response serviceDoc = get("/", Map.of());
		assertEquals(200, serviceDoc.status());
		assertTrue(serviceDoc.body().contains("\"Product\""));

		Response metadata = get("/$metadata", Map.of());
		assertEquals(200, metadata.status());
		assertTrue(metadata.body().contains("edmx:Edmx"), "CSDL document");
		assertTrue(metadata.body().contains("EntityType") && metadata.body().contains("Product"));
		assertTrue(metadata.body().contains("Org.OData.Core.V1.ODataVersions")
				&& metadata.body().contains("4.0 4.01"),
				"the served protocol versions are announced on the container (13.1.2)");
		assertTrue(metadata.body().indexOf("edmx:Reference") < metadata.body().indexOf("DataServices"),
				"the Core vocabulary reference precedes DataServices");
		assertTrue(metadata.body().contains("Org.OData.Capabilities.V1.ConformanceLevel")
				&& metadata.body().contains("ConformanceLevelType/Advanced"),
				"the conformance level is advertised (12 / 13.2.1 SHOULD)");
		assertTrue(metadata.body().contains("Org.OData.Capabilities.V1.BatchSupported")
				&& metadata.body().contains("Org.OData.Capabilities.V1.AsynchronousRequestsSupported"),
				"capabilities are advertised ($batch now supported, async still false)");
		assertTrue(metadata.body().contains("Org.OData.Capabilities.V1.xml"),
				"the Capabilities vocabulary reference resolves the terms");
	}

	@Test
	@DisplayName("destructive: injection-style and malformed $filter → 400, backend untouched")
	void badFilters() throws Exception {
		lastQuery.set(null);
		for (String attack : List.of(
				"name eq 'a' or 1=1 --",           // SQL-injection style
				"name eq 'a'; DROP TABLE users",   // statement smuggling
				"nosuchproperty eq 1",             // unknown property probing
				"frobnicate(name) eq 1",           // unknown function
				"name eq 'unterminated")) {        // broken literal
			Response response = get("/Product", Map.of("$filter", attack));
			assertEquals(400, response.status(), attack);
			assertTrue(response.body().startsWith("{\"error\""), attack);
		}
		assertEquals(null, lastQuery.get(), "no attack input ever reached the backend");
	}

	@Test
	@DisplayName("destructive: resource exhaustion — length, nesting, $top ceiling")
	void exhaustionLimits() throws Exception {
		assertEquals(400, get("/Product",
				Map.of("$filter", "name eq '" + "x".repeat(500) + "'")).status(), "length limit (128)");

		String parenBomb = "(".repeat(50) + "name eq 'x'" + ")".repeat(50);
		assertEquals(400, get("/Product", Map.of("$filter", parenBomb)).status(), "nesting limit (8)");

		get("/Product", Map.of("$top", "999999"));
		assertEquals(51, lastQuery.get().top(), "$top capped at ceiling (+1 = nextLink peek)");
		get("/Product", Map.of());
		assertEquals(51, lastQuery.get().top(), "ceiling applies even without $top (+1 peek)");

		assertEquals(400, get("/Product", Map.of("$top", "-5")).status(), "negative paging");
		assertEquals(400, get("/Product", Map.of("$skip", "abc")).status(), "non-numeric paging");
	}

	@Test
	@DisplayName("destructive: 404/405 and sanitized 500 without internals")
	void errorContract() throws Exception {
		Response unknown = get("/NoSuchSet", Map.of());
		assertEquals(404, unknown.status());
		assertEquals("4.01", unknown.headers().get("OData-Version"), "headers also on errors");

		assertEquals(405, call("TRACE", "/Product", Map.of()).status(),
				"non-OData methods stay rejected (writes are routed since the write path)");

		backendFailure.set(new IllegalStateException("secret connection string: jdbc://internal"));
		Response failure = get("/Product", Map.of());
		assertEquals(500, failure.status());
		assertFalse(failure.body().contains("secret"), "no internals leak: " + failure.body());
		assertFalse(failure.body().contains("IllegalStateException"), "no exception class names");
		assertFalse(failure.body().contains("at org.eclipse"), "no stack traces");
		backendFailure.set(null);
	}

	private EObject product(String id, String name, String price, EObject category) {
		EObject product = pkg.getEFactoryInstance().create(productClass);
		product.eSet(productClass.getEStructuralFeature("id"), id);
		product.eSet(productClass.getEStructuralFeature("name"), name);
		if (price != null) {
			product.eSet(productClass.getEStructuralFeature("price"), new BigDecimal(price));
		}
		if (category != null) {
			product.eSet(productClass.getEStructuralFeature("category"), category);
		}
		return product;
	}

	@Test
	@DisplayName("single entity: key becomes a typed AST — quotes cannot smuggle expressions")
	void singleEntity() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		Response found = get("/Product('p1')", Map.of());
		assertEquals(200, found.status());
		assertTrue(found.body().contains("$entity"), found.body());
		assertTrue(found.body().contains("\"Milk\""), found.body());
		assertEquals("=", ((OperationCallExp) lastQuery.get().filter()).getName());

		backendResult = List.of();
		assertEquals(404, get("/Product('missing')", Map.of()).status());

		// key injection: the escaped quote stays literal data, never an expression
		get("/Product('a'' or 1 eq 1''')", Map.of());
		OperationCallExp injected = (OperationCallExp) lastQuery.get().filter();
		assertEquals("a' or 1 eq 1'",
				((StringLiteralExp) injected.getOwnedArguments().get(0)).getStringSymbol(),
				"the whole attack string is ONE literal value");

		assertEquals(404, get("/Product('a'' or 1 eq 1)", Map.of()).status(),
				"unterminated quote = unparseable path = no such resource (never repaired)");
		assertEquals(404, get("/Product(abc def)", Map.of()).status(), "malformed key = 404");
	}

	@Test
	@DisplayName("$select shapes the payload (key survives), $expand inlines navigations")
	void selectAndExpand() throws Exception {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		dairy.eSet(categoryClass.getEStructuralFeature("name"), "Dairy");
		backendResult = List.of(product("p1", "Milk", "1.20", dairy));

		Response selected = get("/Product", Map.of("$select", "name"));
		assertTrue(selected.body().contains("\"Milk\""), selected.body());
		assertFalse(selected.body().contains("1.20"), "price not selected: " + selected.body());
		assertTrue(selected.body().contains("p1"), "key always survives $select");

		Response plain = get("/Product", Map.of());
		assertFalse(plain.body().contains("Dairy"), "navigation omitted by default: " + plain.body());
		Response expanded = get("/Product", Map.of("$expand", "category"));
		assertTrue(expanded.body().contains("\"Dairy\""), "expanded inline: " + expanded.body());

		assertEquals(400, get("/Product", Map.of("$select", "nosuch")).status());
		assertEquals(400, get("/Product", Map.of("$expand", "nosuch")).status());
		assertEquals(400, get("/Product", Map.of("$expand", "name")).status(), "attribute is not expandable");
	}

	@Test
	@DisplayName("$expand with nested $filter trims the expanded collection (copies only)")
	void filterInExpand() throws Exception {
		EClass reviewClass = EcoreHelper.getEClass(pkg, "Review");
		EObject great = pkg.getEFactoryInstance().create(reviewClass);
		great.eSet(reviewClass.getEStructuralFeature("stars"), 5);
		great.eSet(reviewClass.getEStructuralFeature("comment"), "great");
		EObject poor = pkg.getEFactoryInstance().create(reviewClass);
		poor.eSet(reviewClass.getEStructuralFeature("stars"), 2);
		poor.eSet(reviewClass.getEStructuralFeature("comment"), "poor");
		EObject milk = product("p1", "Milk", "1.20", null);
		EStructuralFeature reviewsFeature = productClass.getEStructuralFeature("reviews");
		// many-valued reference: eGet returns the live EList (empty here), never null
		@SuppressWarnings("unchecked")
		List<EObject> reviews = (List<EObject>) milk.eGet(reviewsFeature);
		reviews.addAll(List.of(great, poor));
		backendResult = List.of(milk);

		Response filtered = get("/Product", Map.of("$expand", "reviews($filter=stars ge 4)"));
		assertEquals(200, filtered.status(), filtered.body());
		assertTrue(filtered.body().contains("\"great\""), filtered.body());
		assertFalse(filtered.body().contains("\"poor\""),
				"filtered out of the expanded collection: " + filtered.body());
		assertEquals(List.of("reviews"), lastQuery.get().expandPaths(),
				"the backend still prefetches the plain navigation");
		assertEquals(2, ((List<?>) milk.eGet(reviewsFeature)).size(),
				"the nested filter never mutates backend objects");

		Response single = get("/Product('p1')", Map.of("$expand", "reviews($filter=stars ge 4)"));
		assertTrue(single.body().contains("\"great\"") && !single.body().contains("\"poor\""),
				"single-entity reads filter the same way: " + single.body());

		assertEquals(400, get("/Product", Map.of("$expand", "reviews($levels=2)")).status(),
				"$levels needs a self-recursive navigation");
		assertEquals(400, get("/Product", Map.of("$expand", "category($filter=name eq 'x')")).status(),
				"nested $filter needs a collection-valued navigation");
		assertEquals(400, get("/Product", Map.of("$expand", "reviews($filter=nosuch eq 1)")).status(),
				"the nested expression parses against the TARGET type");
	}

	@Test
	@DisplayName("$apply: rows as JSON; incompatible combinations and XML rejected; 501 without support")
	void applyEndpoint() throws Exception {
		applyResult = List.of(Map.of("Total", new BigDecimal("5.70")));
		Response rows = get("/Product", Map.of("$apply",
				"groupby((category/name),aggregate(price with sum as Total))"));
		assertEquals(200, rows.status());
		assertTrue(rows.body().contains("\"Total\":5.70"), rows.body());

		// $filter AFTER the pipeline: aggregate aliases are in scope, reaches the backend typed
		Response combined = get("/Product", Map.of(
				"$apply", "groupby((category/name),aggregate(price with sum as Total))",
				"$filter", "Total gt 3.00", "$top", "5", "$count", "true"));
		assertEquals(200, combined.status(), combined.body());
		org.eclipse.fennec.odata.persistence.api.ApplyQuery applied = lastApplyQuery.get();
		assertTrue(applied.rowFilter() != null, "row filter forwarded");
		assertEquals(6, applied.top(), "requested 5 + nextLink peek");
		assertTrue(applied.count());
		assertEquals(400, get("/Product", Map.of("$apply", "filter(price gt 1)", "$select", "name"))
				.status(), "$select on rows is rejected");
		assertEquals(400, get("/Product", Map.of("$apply", "filter(price gt 1)", "$format", "xml"))
				.status(), "$apply is JSON-only");
		assertEquals(400, get("/Product", Map.of("$apply", "frobnicate(price gt 1)")).status());

		applySupported = false;
		assertEquals(501, get("/Product", Map.of("$apply", "filter(price gt 1)")).status());
		applySupported = true;
	}

	@Test
	@DisplayName("content negotiation: $format=xml / Accept → XMI, default JSON")
	void formats() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response xml = get("/Product", Map.of("$format", "xml"));
		assertEquals(200, xml.status());
		assertTrue(xml.body().startsWith("<?xml"), xml.body());
		assertTrue(xml.body().contains("Milk"), xml.body());

		Response viaAccept = call("GET", "/Product", Map.of(), "application/xml");
		assertTrue(viaAccept.body().startsWith("<?xml"), "Accept: application/xml → XMI");

		// XMI is sparse: unset (= deselected) features are simply absent from the document
		Response selectedXml = get("/Product", Map.of("$format", "xml", "$select", "name"));
		assertTrue(selectedXml.body().contains("Milk"), selectedXml.body());
		assertFalse(selectedXml.body().contains("price"), "deselected attribute absent: " + selectedXml.body());
		assertTrue(selectedXml.body().contains("p1"), "key survives $select in XMI too");

		Response json = call("GET", "/Product", Map.of(), "application/json, application/xml");
		assertTrue(json.body().startsWith("{"), "JSON wins when acceptable");

		assertEquals(400, get("/Product", Map.of("$format", "yaml")).status(), "unsupported format");
	}

	@Test
	@DisplayName("conformance: partial results carry @odata.nextLink (server-driven paging)")
	void nextLink() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null),
				product("p2", "Cheese", "4.50", null), product("p3", "Bread", "2.80", null));

		Response partial = get("/Product", Map.of("$top", "2", "$filter", "price gt 0.5"));
		assertEquals(200, partial.status());
		assertTrue(partial.body().contains("\"@odata.nextLink\""), partial.body());
		assertTrue(partial.body().contains("$skip=2"), "skip advanced past the page: " + partial.body());
		assertTrue(partial.body().contains("%24filter=") || partial.body().contains("$filter="),
				"other options preserved: " + partial.body());
		assertFalse(partial.body().contains("\"Bread\""), "page trimmed to $top");

		Response complete = get("/Product", Map.of());
		assertFalse(complete.body().contains("@odata.nextLink"),
				"no link when everything fits: " + complete.body());
	}

	@Test
	@DisplayName("conformance: OData-MaxVersion semantics and 501 for unsupported options")
	void versionAndOptionContract() throws Exception {
		assertEquals(400, call("GET", "/Product", Map.of(), null, "3.0").status(),
				"MaxVersion below 4.0 fails the request");
		// 8.1.5 negotiation: the RESPONSE OData-Version follows the pinned MaxVersion, not just 200
		Response pinned40 = call("GET", "/Product", Map.of(), null, "4.0");
		assertEquals(200, pinned40.status());
		assertEquals("4.0", pinned40.headers().get("OData-Version"),
				"OData-MaxVersion: 4.0 pins the response to 4.0");
		Response v401 = call("GET", "/Product", Map.of(), null, "4.01");
		assertEquals(200, v401.status());
		assertEquals("4.01", v401.headers().get("OData-Version"), "otherwise the response is 4.01");

		assertEquals(200, get("/Product", Map.of("$search", "milk")).status(),
				"$search is implemented → 200 (13.1.2 SHOULD)");
		assertEquals(501, get("/Product", Map.of("$schemaversion", "1")).status(),
				"a still-unimplemented known option → 501");
		assertEquals(400, get("/Product", Map.of("$frobnicate", "x")).status(),
				"unknown $-option → 400");
	}

	@Test
	@DisplayName("unbound function import: resolved+dispatched to a handler; 501 without one; 404 unknown")
	void unboundFunctionImport() throws Exception {
		// resolved (the model declares it) but no handler yet → 501
		assertEquals(501, get("/doubleOf(n=21)", Map.of()).status());

		servlet.addOperationHandler(new ODataOperationHandler() {
			@Override
			public boolean handles(String qualifiedOperationName) {
				return qualifiedOperationName.endsWith(".doubleOf");
			}

			@Override
			public Object invoke(org.eclipse.emf.ecore.EOperation operation, EObject boundInstance,
					Map<String, Object> parameters) {
				return ((Number) parameters.get("n")).intValue() * 2;
			}
		});

		Response ok = get("/doubleOf(n=21)", Map.of());
		assertEquals(200, ok.status(), ok.body());
		assertTrue(ok.body().contains("\"value\":42"), ok.body());

		assertEquals(404, get("/nosuchfunc(n=1)", Map.of()).status(), "unknown function import → 404");
	}

	@Test
	@DisplayName("function returning an entity serializes as a single entity with $entity context")
	void functionReturningEntity() throws Exception {
		servlet.addOperationHandler(new ODataOperationHandler() {
			@Override
			public boolean handles(String qualifiedOperationName) {
				return qualifiedOperationName.endsWith(".featured");
			}

			@Override
			public Object invoke(org.eclipse.emf.ecore.EOperation operation, EObject boundInstance,
					Map<String, Object> parameters) {
				return product("p9", "Featured", "9.99", null);
			}
		});
		Response result = get("/featured()", Map.of());
		assertEquals(200, result.status(), result.body());
		assertTrue(result.body().contains("\"Featured\""), result.body());
		assertTrue(result.body().contains("$entity"), "an entity result carries the $entity context");
	}

	@Test
	@DisplayName("bound function Set(key)/Ns.Func(p=…) is invoked on the addressed entity")
	void boundFunctionOnEntity() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		servlet.addOperationHandler(new ODataOperationHandler() {
			@Override
			public boolean handles(String qualifiedOperationName) {
				return qualifiedOperationName.endsWith(".label");
			}

			@Override
			public Object invoke(org.eclipse.emf.ecore.EOperation operation, EObject boundInstance,
					Map<String, Object> parameters) {
				Object name = boundInstance.eGet(boundInstance.eClass().getEStructuralFeature("name"));
				return parameters.get("prefix") + ":" + name;
			}
		});
		Response result = get("/Product('p1')/webshop.label(prefix='X')", Map.of());
		assertEquals(200, result.status(), result.body());
		assertTrue(result.body().contains("\"value\":\"X:Milk\""), result.body());
	}

	@Test
	@DisplayName("bound action POST Set(key)/Ns.Action is invoked with the body parameters")
	void boundActionOnEntity() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		servlet.addOperationHandler(new ODataOperationHandler() {
			@Override
			public boolean handles(String qualifiedOperationName) {
				return qualifiedOperationName.endsWith(".label");
			}

			@Override
			public Object invoke(org.eclipse.emf.ecore.EOperation operation, EObject boundInstance,
					Map<String, Object> parameters) {
				Object name = boundInstance.eGet(boundInstance.eClass().getEStructuralFeature("name"));
				return parameters.get("prefix") + ":" + name;
			}
		});
		Response result = callWrite("POST", "/Product('p1')/webshop.label",
				"{\"prefix\":\"X\"}", "application/json");
		assertEquals(200, result.status(), result.body());
		assertTrue(result.body().contains("\"value\":\"X:Milk\""), result.body());
	}

	@Test
	@DisplayName("odata.metadata=full emits @odata.type/@odata.id; minimal (default) omits them")
	void metadataFull() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response minimal = get("/Product('p1')", Map.of());
		assertEquals(200, minimal.status(), minimal.body());
		assertFalse(minimal.body().contains("\"@odata.type\""),
				"minimal omits @odata.type: " + minimal.body());

		Response full = call("GET", "/Product('p1')", Map.of(),
				"application/json;odata.metadata=full", null, Map.of());
		assertEquals(200, full.status(), full.body());
		assertTrue(full.body().contains("\"@odata.type\""), "full carries @odata.type: " + full.body());
		assertTrue(full.body().contains("\"@odata.id\""), "full carries @odata.id: " + full.body());
	}

	@Test
	@DisplayName("#154: full metadata writes #Namespace.Type and no codec members")
	void fullMetadataTypeControl() throws Exception {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		backendResult = List.of(product("p1", "Milk", "1.20", dairy));

		Response full = call("GET", "/Product('p1')", Map.of("$expand", "category"),
				"application/json;odata.metadata=full", null, Map.of());
		assertEquals(200, full.status(), full.body());
		assertTrue(full.body().contains("\"@odata.type\":\"#webshop.Product\""), full.body());
		assertTrue(full.body().contains("\"@odata.type\":\"#webshop.Category\""),
				"an expanded child carries its own qualified type: " + full.body());
		assertFalse(full.body().contains("_schema"), "the codec's schema member is not OData: "
				+ full.body());
		// nothing else of the codec's own leaks either
		ODataServlet.JSON.readTree(full.body()).propertyNames().forEach(
				name -> assertFalse(name.startsWith("_"),
						"codec-internal member '" + name + "' in an OData payload: " + full.body()));

		// one spelling for the type: full and minimal agree on a derived instance
		EClass discounted = EcoreHelper.getEClass(pkg, "DiscountedProduct");
		EObject sale = pkg.getEFactoryInstance().create(discounted);
		sale.eSet(discounted.getEStructuralFeature("id"), "d1");
		sale.eSet(discounted.getEStructuralFeature("name"), "SaleMilk");
		backendResult = List.of(sale);
		String derivedFull = call("GET", "/Product", Map.of(),
				"application/json;odata.metadata=full", null, Map.of()).body();
		assertTrue(derivedFull.contains("\"@odata.type\":\"#webshop.DiscountedProduct\""), derivedFull);
		assertTrue(get("/Product", Map.of()).body()
				.contains("\"@odata.type\":\"#webshop.DiscountedProduct\""),
				"minimal spells the discriminator the same way");

		// metadata=none keeps omitting all of it
		String none = call("GET", "/Product", Map.of(),
				"application/json;odata.metadata=none", null, Map.of()).body();
		assertFalse(none.contains("@odata.type"), none);
		assertFalse(none.contains("_schema"), none);

		// what the service writes under full metadata, it reads back
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		String written = call("GET", "/Product('p1')", Map.of(),
				"application/json;odata.metadata=full", null, Map.of()).body();
		Response echoed = callWrite("POST", "/Product", written, "application/json");
		assertEquals(201, echoed.status(), "a full-metadata payload is accepted back: "
				+ echoed.body());
		assertEquals("Milk", lastWritePayload.get()
				.eGet(productClass.getEStructuralFeature("name")), "and decodes to the same entity");
	}

	@Test
	@DisplayName("odata.metadata=none omits ALL control info except @odata.count/@odata.nextLink")
	void metadataNone() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response collection = call("GET", "/Product", Map.of("$count", "true"),
				"application/json;odata.metadata=none", null, Map.of());
		assertEquals(200, collection.status(), collection.body());
		assertFalse(collection.body().contains("@odata.context"),
				"none omits the context URL: " + collection.body());
		assertTrue(collection.body().contains("\"@odata.count\":1"),
				"count control info stays under none: " + collection.body());
		assertTrue(collection.body().startsWith("{\"@odata.count\""), collection.body());
		assertTrue(collection.headers().getOrDefault("Content-Type", "")
				.contains("odata.metadata=none"), collection.headers().toString());

		Response single = call("GET", "/Product('p1')", Map.of(),
				"application/json;odata.metadata=none", null, Map.of());
		assertEquals(200, single.status(), single.body());
		assertFalse(single.body().contains("@odata"),
				"a single entity under none carries no control info at all: " + single.body());

		// the ETag must not vary with the metadata level — a write with the default level
		// has to match what a none/full GET handed out
		Response minimal = get("/Product('p1')", Map.of());
		assertEquals(minimal.headers().get("ETag"), single.headers().get("ETag"),
				"ETag is pinned to the canonical serialization");

		Response serviceDoc = call("GET", "/", Map.of(),
				"application/json;odata.metadata=none", null, Map.of());
		assertFalse(serviceDoc.body().contains("@odata.context"), serviceDoc.body());
		assertTrue(serviceDoc.body().contains("\"value\":["), serviceDoc.body());
	}

	@Test
	@DisplayName("key-as-segment: Product/p1 routes like Product('p1'), declared properties win")
	void keyAsSegment() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response canonical = get("/Product('p1')", Map.of());
		Response segment = get("/Product/p1", Map.of());
		assertEquals(200, segment.status(), segment.body());
		assertEquals(canonical.body(), segment.body(), "both key conventions address the same entity");

		Response property = get("/Product/p1/name", Map.of());
		assertEquals(200, property.status(), property.body());
		assertTrue(property.body().contains("\"value\":\"Milk\""), property.body());

		assertEquals(404, get("/Product/name", Map.of()).status(),
				"a declared property name is NOT folded into a key");

		// write path: DELETE with the key as segment
		Response deleted = callWrite("DELETE", "/Product/p1", Map.of(), null, null,
				Map.of("If-Match", "*"));
		assertEquals(204, deleted.status(), deleted.body());
		assertEquals("'p1'", lastWriteKey.get(), "the folded key reaches the backend quoted");
	}

	@Test
	@DisplayName("key aliases: Product(@k)?@k='p1' resolves; a missing alias value is a 400")
	void keyAliases() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		Response resolved = get("/Product(@k)", Map.of("@k", "'p1'"));
		assertEquals(200, resolved.status(), resolved.body());
		assertTrue(resolved.body().contains("\"name\":\"Milk\""), resolved.body());
		assertEquals(400, get("/Product(@k)", Map.of()).status(), "unresolved alias");
	}

	@Test
	@DisplayName("$crossjoin/$all parse but answer an honest 501 ($entity is implemented, #151)")
	void advancedUrlForms() throws Exception {
		assertEquals(501, get("/$crossjoin(Product,Category)", Map.of()).status());
		assertEquals(501, get("/$all", Map.of()).status());
	}

	@Test
	@DisplayName("#151: $entity?$id= addresses an entity by its id, type cast included")
	void entityById() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		// it IS the keyed request: same body, same context URL, same ETag
		Response keyed = get("/Product('p1')", Map.of());
		Response byId = get("/$entity", Map.of("$id", "Product('p1')"));
		assertEquals(200, byId.status(), byId.body());
		assertEquals(keyed.body(), byId.body(), "$entity?$id= answers the keyed response");
		assertEquals(keyed.headers().get("ETag"), byId.headers().get("ETag"));
		assertTrue(byId.body().contains("$metadata#Product/$entity"), byId.body());

		// every spelling of the id: absolute, root-relative, service-relative, key-as-segment
		assertEquals(200, get("/$entity",
				Map.of("$id", "http://host/odata/Product('p1')")).status());
		assertEquals(200, get("/$entity", Map.of("$id", "/odata/Product('p1')")).status());
		assertEquals(200, get("/$entity", Map.of("$id", "Product/p1")).status());
		assertEquals(200, get("/$entity", Map.of("id", "Product('p1')")).status(),
				"the $-less spelling is grammatical too");

		// the point of the form: a key the keyed URL cannot carry over HTTP
		String iri = "http://ex.org/dcat/datasets/air#a";
		backendResult = List.of(product(iri, "Air", "1.00", null));
		Response byIri = get("/$entity", Map.of("$id", "Product('" + iri + "')"));
		assertEquals(200, byIri.status(), byIri.body());
		assertTrue(byIri.body().contains("\"id\":\"" + iri + "\""), byIri.body());
		assertNotNull(lastQuery.get().filter(), "the id became a key filter for the backend");

		// $id is mandatory ([OData-URL] 4.3.4: the uncast form takes $id and $format)
		assertEquals(400, get("/$entity", Map.of()).status());
		assertEquals(400, get("/$entity", Map.of("$format", "json")).status());
		assertEquals(400, get("/$entity", Map.of("$id", "Product('p1')", "$select", "name")).status(),
				"$select needs the cast form");
		assertEquals(400, get("/$entity", Map.of("$id", "Product('p1')", "$filter", "true")).status());

		// the host is not compared (#152): the same root seen through a proxy is this service
		assertEquals(200, get("/$entity", Map.of("$id", "https://proxy.example/odata/Product('p1')"))
				.status());
		// an id below a FOREIGN root addresses nothing here, nor does an unknown set
		assertEquals(400, get("/$entity", Map.of("$id", "http://other/elsewhere/Product('p1')")).status());
		assertEquals(400, get("/$entity", Map.of("$id", "Nonsuch('p1')")).status());
		assertEquals(400, get("/$entity", Map.of("$id", "Product")).status(), "a set is no entity-id");
		backendResult = List.of();
		assertEquals(404, get("/$entity", Map.of("$id", "Product('nope')")).status());

		// the cast form takes a shape, and checks the instance
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		Response cast = get("/$entity/webshop.Product",
				Map.of("$id", "Product('p1')", "$select", "name"));
		assertEquals(200, cast.status(), cast.body());
		assertTrue(cast.body().contains("$metadata#Product/$entity"),
				"the cast form keeps the keyed context URL: " + cast.body());
		assertTrue(cast.body().contains("\"name\":\"Milk\"") && !cast.body().contains("\"price\""),
				"the cast form shapes with $select: " + cast.body());
		assertEquals(404, get("/$entity/webshop.DiscountedProduct",
				Map.of("$id", "Product('p1')")).status(), "not an instance of the cast type");
		assertEquals(404, get("/$entity/webshop.Nonsuch", Map.of("$id", "Product('p1')")).status());

		// $crossjoin/$all keep their 501, and $id stays unsupported elsewhere
		assertEquals(501, get("/Product", Map.of("$id", "Product('p1')")).status());
	}

	@Test
	@DisplayName("IEEE754Compatible=true: Edm.Decimal/Int64 and @odata.count travel as strings")
	void ieee754Compatible() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response plain = get("/Product('p1')", Map.of());
		assertTrue(plain.body().contains("\"price\":1.20"),
				"default: decimals are JSON numbers: " + plain.body());

		Response compatible = call("GET", "/Product('p1')", Map.of(),
				"application/json;IEEE754Compatible=true", null, Map.of());
		assertEquals(200, compatible.status(), compatible.body());
		assertTrue(compatible.body().contains("\"price\":\"1.20\""),
				"IEEE754Compatible: decimals are strings: " + compatible.body());
		assertTrue(compatible.headers().getOrDefault("Content-Type", "")
				.contains("IEEE754Compatible=true"), compatible.headers().toString());
		assertEquals(plain.headers().get("ETag"), compatible.headers().get("ETag"),
				"the ETag must not vary with the number representation");

		Response counted = call("GET", "/Product", Map.of("$count", "true"),
				"application/json;IEEE754Compatible=true", null, Map.of());
		assertTrue(counted.body().contains("\"@odata.count\":\"1\""),
				"@odata.count is Edm.Int64 → a string: " + counted.body());

		// write path: a declared IEEE754Compatible payload carries decimals as strings
		Response created = callWrite("POST", "/Product",
				"{\"id\":\"p9\",\"name\":\"Butter\",\"price\":\"2.35\"}",
				"application/json;IEEE754Compatible=true");
		assertEquals(201, created.status(), created.body());
		EObject written = lastWritePayload.get();
		assertEquals(0, new BigDecimal("2.35").compareTo((BigDecimal)
				written.eGet(written.eClass().getEStructuralFeature("price"))),
				"the string form decodes to the exact decimal");
	}

	@Test
	@DisplayName("container singleton: GET /Me serves the backend instance; the service doc lists it")
	void singleton() throws Exception {
		singletonResult = product("me", "Me Product", "9.99", null);
		EAnnotation ann = EcoreFactory.eINSTANCE.createEAnnotation();
		ann.setSource(ODataAnnotationConstants.SINGLETONS_SOURCE);
		ann.getDetails().put("Me", "Product");
		pkg.getEAnnotations().add(ann);
		rebind(pkg); // the published model is captured when the package binds

		Response me = get("/Me", Map.of());
		assertEquals(200, me.status(), me.body());
		assertTrue(me.body().contains("/$metadata#Me\""), "singleton context URL: " + me.body());
		assertTrue(me.body().contains("\"name\":\"Me Product\""), me.body());

		Response serviceDoc = get("/", Map.of());
		assertTrue(serviceDoc.body().contains("\"kind\":\"Singleton\"")
				&& serviceDoc.body().contains("\"name\":\"Me\""), serviceDoc.body());

		singletonResult = null; // no instance → 404
		assertEquals(404, get("/Me", Map.of()).status());
	}

	@Test
	@DisplayName("media entity: GET/PUT Set(key)/$value stream via the MediaService; 501 without one")
	void mediaStream() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		EAnnotation hasStream = EcoreFactory.eINSTANCE.createEAnnotation();
		hasStream.setSource(ODataAnnotationConstants.SOURCE);
		hasStream.getDetails().put(
				ODataAnnotationConstants.HAS_STREAM, "true");
		productClass.getEAnnotations().add(hasStream);

		assertEquals(501, get("/Product('p1')/$value", Map.of()).status(),
				"no MediaService for the type → 501");

		AtomicReference<MediaService.MediaStream> stored =
				new AtomicReference<>(new MediaService.MediaStream(
						"PNG".getBytes(StandardCharsets.UTF_8), "image/png"));
		servlet.addMediaService(new MediaService() {
			@Override
			public boolean supports(EClass entityType) {
				return entityType == productClass;
			}

			@Override
			public Optional<MediaStream> readMedia(EClass entityType, String rawKey) {
				return "'p1'".equals(rawKey) ? Optional.ofNullable(stored.get()) : Optional.empty();
			}

			@Override
			public boolean writeMedia(EClass entityType, String rawKey, MediaStream stream) {
				if (!"'p1'".equals(rawKey)) {
					return false;
				}
				stored.set(stream);
				return true;
			}
		});

		Response read = get("/Product('p1')/$value", Map.of());
		assertEquals(200, read.status(), read.body());
		assertEquals("PNG", read.body(), "the raw stream bytes are served");

		Response write = callWrite("PUT", "/Product('p1')/$value", Map.of(),
				"NEWPNG", "image/png", Map.of("If-Match", "*"));
		assertEquals(204, write.status(), write.body());
		assertEquals("image/png", stored.get().contentType());
		assertEquals("NEWPNG", new String(stored.get().content(),
				StandardCharsets.UTF_8));

		assertEquals(404, get("/Product('missing')/$value", Map.of()).status(),
				"unknown key → no stream → 404");
	}

	@Test
	@DisplayName("compound key predicates ([OData-URL] compoundKey): composite AND, named single, validation")
	void compoundKeys() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		// make the fixture composite-keyed for this test (pkg reloads per test) — declared the
		// canonical way, on the type: Ecore allows at most one isID attribute, so the runtime has to
		// read the identity declaration to see a composite key at all (#35)
		EAnnotation identity = EcoreFactory.eINSTANCE.createEAnnotation();
		identity.setSource(ODataAnnotationConstants.IDENTITY_SOURCE);
		identity.getDetails().put(ODataAnnotationConstants.ID_FEATURES, "id,name");
		productClass.getEAnnotations().add(identity);

		Response composite = get("/Product(id='p1',name='Milk')", Map.of());
		assertEquals(200, composite.status(), composite.body());
		assertEquals("and", ((OperationCallExp) lastQuery.get().filter()).getName(),
				"a composite key becomes an AND of typed equalities");

		assertEquals(400, get("/Product(id='p1')", Map.of()).status(),
				"a compound predicate must name ALL key properties");
		assertEquals(400, get("/Product(id='p1',rating=3)", Map.of()).status(),
				"non-key components are rejected");
		Response patched = callWrite("PATCH", "/Product(id='p1',name='Milk')", Map.of(),
				"{\"rating\":5}", "application/json", Map.of("If-Match", "*"));
		assertEquals(204, patched.status(), "entity-level composite writes go through the"
				+ " named-key SPI: " + patched.body());
		assertTrue(lastWriteKey.get().contains("id='p1'") && lastWriteKey.get().contains("name='Milk'"),
				lastWriteKey.get());
		assertEquals(204, callWrite("DELETE", "/Product(id='p1',name='Milk')", Map.of(),
				null, null, Map.of("If-Match", "*")).status());
		assertEquals(501, callWrite("PUT", "/Product(id='p1',name='Milk')/category/$ref", Map.of(),
				"{\"@odata.id\":\"Category('c1')\"}", "application/json",
				Map.of("If-Match", "*")).status(),
				"below-entity writes on composite keys stay refused");

	}

	@Test
	@DisplayName("the named single-key form Set(id='x') is spec-legal too ([OData-URL] compoundKey)")
	void namedSingleKeyForm() throws Exception {
		// its own test rather than a second phase of compoundKeys: the servlet caches the resolved
		// profile per package (as it does for cast resolution), so a fixture whose key changes
		// mid-test would be served from the stale profile
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response namedSingle = get("/Product(id='p1')", Map.of());
		assertEquals(200, namedSingle.status(), namedSingle.body());
		assertEquals("=", ((OperationCallExp) lastQuery.get().filter()).getName());
	}

	@Test
	@DisplayName("multipart $batch (the 4.0 wire form): parts + change set dispatch; multipart answer")
	void multipartBatch() throws Exception {
		servlet.activate(Map.of()); // default limits — the multipart envelope exceeds the tiny test cap
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		String body = "--b\r\n"
				+ "Content-Type: application/http\r\n"
				+ "Content-Transfer-Encoding: binary\r\n\r\n"
				+ "GET Product('p1') HTTP/1.1\r\n"
				+ "Accept: application/json\r\n\r\n\r\n"
				+ "--b\r\n"
				+ "Content-Type: multipart/mixed; boundary=cs1\r\n\r\n"
				+ "--cs1\r\n"
				+ "Content-Type: application/http\r\n"
				+ "Content-ID: 42\r\n\r\n"
				+ "PATCH Product('p1') HTTP/1.1\r\n"
				+ "Content-Type: application/json\r\n"
				+ "If-Match: *\r\n\r\n"
				+ "{\"name\":\"Renamed\"}\r\n"
				+ "--cs1--\r\n"
				+ "--b--\r\n";
		Response result = callWrite("POST", "/$batch", body, "multipart/mixed; boundary=b");
		assertEquals(200, result.status(), result.body());
		assertTrue(result.headers().get("Content-Type").startsWith("multipart/mixed"),
				"the answer is multipart: " + result.headers());
		assertTrue(result.body().contains("HTTP/1.1 200"), "the GET part succeeded: " + result.body());
		assertTrue(result.body().contains("\"name\":\"Milk\""), result.body());
		assertTrue(result.body().contains("Content-ID: 42"), "Content-ID correlates: " + result.body());
		assertTrue(result.body().contains("HTTP/1.1 428")
				|| result.body().contains("HTTP/1.1 204"),
				"the change-set PATCH ran through the normal pipeline: " + result.body());
		servlet.activate(Map.of("odata.max.top", "50",
				"odata.max.expression.length", "128", "odata.max.nesting.depth", "8",
				"odata.max.body.size", "256")); // restore the test limits
	}

	@Test
	@DisplayName("key literal form must match the key property's type (400, not a silent 404)")
	void keyLiteralTypeValidation() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		assertEquals(200, get("/Product('p1')", Map.of()).status(), "string key, quoted literal");
		assertEquals(400, get("/Product(42)", Map.of()).status(),
				"a plain-number literal against a string key is malformed");
	}

	@Test
	@DisplayName("CORS: disabled by default; preflight + headers when configured")
	void cors() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		Response without = get("/Product", Map.of());
		assertNull(without.headers().get("Access-Control-Allow-Origin"),
				"no CORS headers unless configured");

		servlet.activate(Map.of("odata.cors.origin", "*"));
		Response preflight = call("OPTIONS", "/Product", Map.of(), null, null,
				Map.of("Origin", "https://xodata.example"));
		assertEquals(204, preflight.status());
		assertEquals("*", preflight.headers().get("Access-Control-Allow-Origin"));
		assertTrue(preflight.headers().get("Access-Control-Allow-Headers").contains("If-Match"));

		Response withCors = get("/Product", Map.of());
		assertEquals("*", withCors.headers().get("Access-Control-Allow-Origin"));
		assertTrue(withCors.headers().get("Access-Control-Expose-Headers").contains("ETag"));

		servlet.activate(Map.of("odata.cors.origin", "https://allowed.example"));
		Response allowed = call("GET", "/Product", Map.of(), null, null,
				Map.of("Origin", "https://allowed.example"));
		assertEquals("https://allowed.example", allowed.headers().get("Access-Control-Allow-Origin"));
		Response denied = call("GET", "/Product", Map.of(), null, null,
				Map.of("Origin", "https://evil.example"));
		assertNull(denied.headers().get("Access-Control-Allow-Origin"),
				"non-allowlisted origins get no CORS headers");

		servlet.activate(Map.of()); // restore for the other tests
	}

	@Test
	@DisplayName("CORS: an allowlist echo sets Vary: Origin (shared-cache poisoning guard)")
	void corsVariesByOrigin() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		servlet.activate(Map.of("odata.cors.origin", "https://allowed.example"));
		try {
			Response allowed = call("GET", "/Product", Map.of(), null, null,
					Map.of("Origin", "https://allowed.example"));
			assertEquals("https://allowed.example", allowed.headers().get("Access-Control-Allow-Origin"));
			assertEquals("Origin", allowed.headers().get("Vary"),
					"an allowlisted-origin echo must carry Vary: Origin");
		} finally {
			servlet.activate(Map.of());
		}
	}

	@Test
	@DisplayName("content negotiation: an unsatisfiable Accept header → 406, satisfiable/wildcard → 200")
	void contentNegotiation406() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		assertEquals(406, call("GET", "/Product", Map.of(), "text/csv", null, Map.of()).status(),
				"a type we never emit is unacceptable");
		assertEquals(406, call("GET", "/Product", Map.of(), "application/atom+xml", null, Map.of())
				.status(), "Atom is not emitted (4.01 deprecated)");
		assertEquals(200, call("GET", "/Product", Map.of(), "application/json", null, Map.of()).status());
		assertEquals(200, call("GET", "/Product", Map.of(), "*/*", null, Map.of()).status());
		assertEquals(200, call("GET", "/Product", Map.of(),
				"application/json;odata.metadata=minimal", null, Map.of()).status(),
				"a parameterised json range is acceptable");
	}

	@Test
	@DisplayName("renamed entity sets ([OData-CSDL] 13.2): served, listed and emitted under the set name")
	void renamedEntitySets() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		EAnnotation sets = EcoreFactory.eINSTANCE.createEAnnotation();
		sets.setSource(ODataAnnotationConstants.ENTITY_SETS_SOURCE);
		sets.getDetails().put("Items", "Product"); // the set's name differs from its type's
		pkg.getEAnnotations().add(sets);
		rebind(pkg); // the published model is captured when the package binds

		Response collection = get("/Items", Map.of());
		assertEquals(200, collection.status(), collection.body());
		assertTrue(collection.body().contains("\"name\":\"Milk\""), collection.body());

		Response one = get("/Items('p1')", Map.of());
		assertEquals(200, one.status(), one.body());

		Response serviceDoc = get("/", Map.of());
		assertTrue(serviceDoc.body().contains("\"name\":\"Items\""),
				"the service document lists the set name: " + serviceDoc.body());

		Response metadata = get("/$metadata", Map.of());
		assertTrue(metadata.body().contains("Name=\"Items\""),
				"$metadata emits the renamed set: " + metadata.body());
	}

	@Test
	@DisplayName("odata.model.packages: a root publishes its model, not the runtime's package registry")
	void packageAllowlist() throws Exception {
		EPackage other = EcoreFactory.eINSTANCE.createEPackage();
		other.setName("other");
		other.setNsPrefix("other");
		other.setNsURI("http://example.org/other");
		EClass widget = EcoreFactory.eINSTANCE.createEClass();
		widget.setName("Widget");
		other.getEClassifiers().add(widget);
		servlet.addEPackage(other);

		Response everything = get("/$metadata", Map.of());
		assertTrue(everything.body().contains("Namespace=\"other\"") && everything.body().contains("Widget"),
				"unconfigured, every bound package is a schema: " + everything.body());
		assertTrue(get("/", Map.of()).body().contains("\"Widget\""));

		servlet.activate(Map.of("odata.model.packages", pkg.getNsURI()));

		Response metadata = get("/$metadata", Map.of());
		assertEquals(200, metadata.status());
		assertTrue(metadata.body().contains("Namespace=\"webshop\""), metadata.body());
		assertFalse(metadata.body().contains("Widget"),
				"the foreign package is no schema of this root: " + metadata.body());
		Response serviceDoc = get("/", Map.of());
		assertTrue(serviceDoc.body().contains("\"Product\"") && !serviceDoc.body().contains("Widget"),
				serviceDoc.body());
		Response widgets = get("/Widget", Map.of());
		assertEquals(404, widgets.status(), "outside the allowlist is unknown, not a leak: " + widgets.body());
		assertTrue(widgets.body().contains("unknown entity set"), widgets.body());

		servlet.removeEPackage(other);
		servlet.activate(Map.of());
	}

	/** A product with only its key and price set: every other property is null, default or empty. */
	private EObject sparseProduct() {
		EObject product = pkg.getEFactoryInstance().create(productClass);
		product.eSet(productClass.getEStructuralFeature("id"), "p1");
		product.eSet(productClass.getEStructuralFeature("price"), new BigDecimal("1.20"));
		return product;
	}

	@Test
	@DisplayName("null, default (0/false) and empty-collection values are in the payload — only omit-values may drop them")
	void nullDefaultAndEmptyValuesAreWritten() throws Exception {
		backendResult = List.of(sparseProduct());

		Response response = get("/Product", Map.of());

		assertEquals(200, response.status());
		String body = response.body();
		assertTrue(body.contains("\"name\":null"), body);
		assertTrue(body.contains("\"released\":null"), body);
		assertTrue(body.contains("\"rating\":0"), "a real 0 is a value, not an absent property: " + body);
		assertTrue(body.contains("\"active\":false"), body);
		assertTrue(body.contains("\"tags\":[]"), "collections can never be omitted (8.2.8.6): " + body);
		assertTrue(body.contains("\"reviews\":[]"), "complex collection: " + body);
		assertTrue(body.contains("\"price\":1.20"), "the decimal keeps its scale: " + body);
		assertFalse(body.contains("\"category\""), "non-expanded navigation stays out: " + body);
		assertFalse(body.contains("\"accessories\""), "non-expanded navigation stays out: " + body);
	}

	@Test
	@DisplayName("$select: a selected null property is written, unselected ones stay out")
	void selectedNullPropertyIsWritten() throws Exception {
		backendResult = List.of(sparseProduct());

		String body = get("/Product", Map.of("$select", "name,rating")).body();

		assertTrue(body.contains("\"name\":null") && body.contains("\"rating\":0"), body);
		assertTrue(body.contains("\"id\":\"p1\""), "the key always stays: " + body);
		assertFalse(body.contains("\"price\"") || body.contains("\"tags\"") || body.contains("\"active\""),
				"unselected properties stay out: " + body);
	}

	@Test
	@DisplayName("$expand of an empty navigation: null for single-valued, [] for collection-valued")
	void expandedEmptyNavigation() throws Exception {
		backendResult = List.of(sparseProduct());

		String body = get("/Product", Map.of("$expand", "category,accessories")).body();

		assertTrue(body.contains("\"category\":null"), body);
		assertTrue(body.contains("\"accessories\":[]"), body);
	}

	@Test
	@DisplayName("$expand: the expanded entity carries its null properties, but not its own navigation")
	void expandedEntityCarriesNullProperties() throws Exception {
		EObject product = sparseProduct();
		EObject accessory = pkg.getEFactoryInstance().create(productClass);
		accessory.eSet(productClass.getEStructuralFeature("id"), "a1");
		@SuppressWarnings("unchecked")
		List<EObject> accessories = (List<EObject>) product.eGet(productClass.getEStructuralFeature("accessories"));
		accessories.add(accessory);
		backendResult = List.of(product);

		String body = get("/Product", Map.of("$expand", "accessories")).body();

		String expanded = body.substring(body.indexOf("\"accessories\""));
		assertTrue(expanded.contains("\"id\":\"a1\"") && expanded.contains("\"name\":null"), body);
		assertFalse(expanded.contains("\"category\"") || expanded.contains("\"accessories\":["
				+ "]"), "the expanded entity's own navigation is not expanded: " + body);
	}

	@Test
	@DisplayName("packages bound before activation build no unfiltered model — no collision warnings (#89)")
	void noModelBeforeActivation() throws Exception {
		EPackage other = EcoreFactory.eINSTANCE.createEPackage();
		other.setName("other");
		other.setNsPrefix("other");
		other.setNsURI("http://example.org/other");
		EClass clash = EcoreFactory.eINSTANCE.createEClass();
		clash.setName("Product"); // same set name as webshop's Product
		other.getEClassifiers().add(clash);

		Logger logger = Logger.getLogger(ServiceModel.class.getName());
		List<String> warnings = new CopyOnWriteArrayList<>();
		Handler capture = new Handler() {
			@Override
			public void publish(LogRecord record) {
				if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
					warnings.add(record.getMessage());
				}
			}

			@Override
			public void flush() {
			}

			@Override
			public void close() {
			}
		};
		logger.addHandler(capture);
		try {
			ODataServlet fresh = new ODataServlet(); // DS order: bind first, activate after
			fresh.addEPackage(pkg);
			fresh.addEPackage(other);
			assertTrue(fresh.model().entitySetNames().isEmpty(), "no model before the allowlist is known");
			assertTrue(warnings.isEmpty(), "pre-activation binds must not warn: " + warnings);

			fresh.activate(Map.of("odata.model.packages", pkg.getNsURI()));
			assertTrue(fresh.model().entitySetNames().contains("Product"), fresh.model().entitySetNames().toString());
			assertTrue(warnings.isEmpty(), "the unpublished package cannot collide: " + warnings);
		} finally {
			logger.removeHandler(capture);
		}
	}

	/** Collects WARNING+ messages of one logger for the duration of {@code work}. */
	private static List<String> warningsWhile(String loggerName, Runnable work) {
		Logger logger = Logger.getLogger(loggerName);
		List<String> warnings = new CopyOnWriteArrayList<>();
		Handler capture = new Handler() {
			@Override
			public void publish(LogRecord record) {
				if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
					warnings.add(record.getMessage());
				}
			}

			@Override
			public void flush() {
			}

			@Override
			public void close() {
			}
		};
		logger.addHandler(capture);
		try {
			work.run();
		} finally {
			logger.removeHandler(capture);
		}
		return warnings;
	}

	@Test
	@DisplayName("#164: a configuration that overrides a published protocol fact is warned about")
	void overriddenProtocolFactsWarn() {
		// DS hands activate the MERGED component properties ([OSGi Cmpn] 112.6), so an override
		// of the component property arrives here looking exactly like this
		List<String> warnings = warningsWhile(ODataServlet.class.getName(),
				() -> new ODataServlet().activate(new HashMap<>(Map.of(
						ODataVersions.VERSIONS_PROPERTY, new String[] { "4.0" },
						ODataVersions.CONFORMS_TO_PROPERTY,
						ODataVersions.SPECIFICATIONS.toArray(new String[0]),
						ODataVersions.CONFORMANCE_LEVEL_PROPERTY, "Minimal"))));

		assertEquals(2, warnings.size(), "one per contradicted fact, not for the untouched one: " + warnings);
		assertTrue(warnings.get(0).contains(ODataVersions.VERSIONS_PROPERTY), warnings.get(0));
		assertTrue(warnings.get(0).contains("[4.0]") && warnings.get(0).contains("[4.0, 4.01]"),
				"names both the configured and the implemented value: " + warnings.get(0));
		assertTrue(warnings.get(1).contains(ODataVersions.CONFORMANCE_LEVEL_PROPERTY)
				&& warnings.get(1).contains("Minimal"), warnings.get(1));
	}

	@Test
	@DisplayName("#164: an ordinary root activates without a word about its protocol facts")
	void untouchedProtocolFactsAreSilent() {
		List<String> fromComponentProperties = warningsWhile(ODataServlet.class.getName(),
				() -> new ODataServlet().activate(new HashMap<>(Map.of(
						ODataVersions.VERSIONS_PROPERTY,
						ODataVersions.SUPPORTED.toArray(new String[0]),
						ODataVersions.CONFORMS_TO_PROPERTY,
						ODataVersions.SPECIFICATIONS.toArray(new String[0]),
						ODataVersions.CONFORMANCE_LEVEL_PROPERTY,
						ODataVersions.CONFORMANCE_LEVEL))));
		assertTrue(fromComponentProperties.isEmpty(),
				"the component's own properties are not an override: " + fromComponentProperties);

		List<String> plain = warningsWhile(ODataServlet.class.getName(),
				() -> new ODataServlet().activate(Map.of("odata.cors.origin", "*")));
		assertTrue(plain.isEmpty(), "an unrelated configuration key says nothing: " + plain);
	}

	@Test
	@DisplayName("service document: @odata.context is <root>/$metadata, without a double slash (#90)")
	void serviceDocumentContextUrl() throws Exception {
		Response serviceDoc = get("/", Map.of());
		assertEquals(200, serviceDoc.status());
		assertTrue(serviceDoc.body().contains("\"@odata.context\":\"/odata/$metadata\""), serviceDoc.body());

		HttpServletRequest bareRoot = mock(HttpServletRequest.class); // <root> without trailing slash
		when(bareRoot.getRequestURI()).thenReturn("/odata/opendata");
		assertEquals("/odata/opendata", ODataServlet.contextRoot(bareRoot));
		when(bareRoot.getRequestURI()).thenReturn("/odata/opendata/");
		assertEquals("/odata/opendata", ODataServlet.contextRoot(bareRoot));
	}

	@Test
	@DisplayName("$metadata carries a strong ETag and Cache-Control: no-cache; If-None-Match answers 304 (#98)")
	void metadataRevalidation() throws Exception {
		Response first = get("/$metadata", Map.of());
		assertEquals(200, first.status());
		String etag = first.headers().get("ETag");
		assertNotNull(etag, first.headers().toString());
		assertTrue(etag.startsWith("\"") && etag.endsWith("\""), "strong validator: " + etag);
		assertEquals("no-cache", first.headers().get("Cache-Control"));
		assertEquals(etag, get("/$metadata", Map.of()).headers().get("ETag"), "stable while the model is");

		Response unchanged = call("GET", "/$metadata", Map.of(), null, null, Map.of("If-None-Match", etag));
		assertEquals(304, unchanged.status());
		assertEquals("", unchanged.body(), "304 has no body");
		assertEquals(etag, unchanged.headers().get("ETag"));
		assertEquals(304, call("GET", "/$metadata", Map.of(), null, null,
				Map.of("If-None-Match", "\"other\", W/" + etag)).status(), "weak comparison, tag list");
		assertEquals(200, call("GET", "/$metadata", Map.of(), null, null,
				Map.of("If-None-Match", "\"other\"")).status());

		String jsonTag = get("/$metadata", Map.of("$format", "json")).headers().get("ETag");
		assertNotNull(jsonTag);
		assertFalse(etag.equals(jsonTag), "XML and JSON CSDL are different representations");
	}

	@Test
	@DisplayName("service document: ETag changes with the published model (#98)")
	void serviceDocumentEtagFollowsModel() throws Exception {
		Response before = get("/", Map.of());
		String etag = before.headers().get("ETag");
		assertNotNull(etag, before.headers().toString());
		assertEquals("no-cache", before.headers().get("Cache-Control"));
		assertEquals(304, call("GET", "/", Map.of(), null, null, Map.of("If-None-Match", etag)).status());

		EPackage other = EcoreFactory.eINSTANCE.createEPackage();
		other.setName("other");
		other.setNsPrefix("other");
		other.setNsURI("http://example.org/other");
		EClass widget = EcoreFactory.eINSTANCE.createEClass();
		widget.setName("Widget");
		other.getEClassifiers().add(widget);
		servlet.addEPackage(other);
		try {
			Response after = call("GET", "/", Map.of(), null, null, Map.of("If-None-Match", etag));
			assertEquals(200, after.status(), "a model change invalidates the client's copy");
			assertTrue(after.body().contains("Widget"), after.body());
			assertFalse(etag.equals(after.headers().get("ETag")));
		} finally {
			servlet.removeEPackage(other);
		}
	}

	@Test
	@DisplayName("odata.cache.control: configurable per root, empty sends none — the ETag stays (#98)")
	void cacheControlConfigurable() throws Exception {
		servlet.activate(Map.of("odata.cache.control", "max-age=60"));
		assertEquals("max-age=60", get("/$metadata", Map.of()).headers().get("Cache-Control"));

		servlet.activate(Map.of("odata.cache.control", ""));
		Response none = get("/$metadata", Map.of());
		assertNull(none.headers().get("Cache-Control"), none.headers().toString());
		assertNotNull(none.headers().get("ETag"));
		servlet.activate(Map.of());
	}

	@Test
	@DisplayName("$metadata of a root narrowed by odata.model.entitysets describes only the sets' type closure (#91)")
	void metadataDescribesOnlyTheTypeClosure() throws Exception {
		NarrowedModelFixture fixture = new NarrowedModelFixture();
		ODataServlet narrowed = new ODataServlet();
		narrowed.addEPackage(fixture.baeder);
		narrowed.addEPackage(fixture.intern);
		narrowed.activate(Map.of("odata.model.entitysets", NarrowedModelFixture.NS_URI + "#Auslastung"));
		ODataServlet previous = servlet;
		servlet = narrowed;
		try {
			String xml = get("/$metadata", Map.of()).body();
			for (String described : List.of("\"Auslastung\"", "\"Messung\"", "\"AuslastungSchaetzung\"",
					"\"Status\"", "\"Zeitraum\"", "\"Bad\"", "\"Prognose\"", "\"prognose\"")) {
				assertTrue(xml.contains("Name=" + described), described + " missing: " + xml);
			}
			for (String internal : List.of("KarteninhaberBesuch", "Feedback", "FeedbackArt",
					"exportFeedback", "Checkin", "Namespace=\"intern\"")) {
				assertFalse(xml.contains(internal), internal + " leaks into $metadata: " + xml);
			}
			String json = get("/$metadata", Map.of("$format", "json")).body();
			assertTrue(json.contains("\"Auslastung\""), json);
			assertFalse(json.contains("KarteninhaberBesuch") || json.contains("exportFeedback"), json);

			assertEquals(404, get("/exportFeedback()", Map.of()).status(),
					"an operation $metadata does not describe cannot be called either");
		} finally {
			servlet = previous;
		}
	}

	@Test
	@DisplayName("a multi-package root declares exactly ONE entity container, cross-package bindings included (#84)")
	void multiPackageRootHasOneEntityContainer() throws Exception {
		EPackage other = EcoreFactory.eINSTANCE.createEPackage();
		other.setName("other");
		other.setNsPrefix("other");
		other.setNsURI("http://example.org/other");
		EClass widget = EcoreFactory.eINSTANCE.createEClass();
		widget.setName("Widget");
		EAttribute id = EcoreFactory.eINSTANCE.createEAttribute();
		id.setName("id");
		id.setEType(EcorePackage.Literals.ESTRING);
		id.setID(true);
		widget.getEStructuralFeatures().add(id);
		EReference product = EcoreFactory.eINSTANCE.createEReference();
		product.setName("product");
		product.setEType(productClass); // navigation INTO the other package's schema
		widget.getEStructuralFeatures().add(product);
		other.getEClassifiers().add(widget);
		servlet.addEPackage(other);
		// configured order decides which schema hosts the container — not the binding order
		servlet.activate(Map.of("odata.model.packages", new String[] { other.getNsURI(), pkg.getNsURI() }));
		try {
			String xml = get("/$metadata", Map.of()).body();
			assertEquals(1, occurrences(xml, "EntityContainer Name="), "exactly one container: " + xml);
			assertEquals(1, occurrences(xml, "Org.OData.Core.V1.ODataVersions"),
					"the service annotations sit on that one container: " + xml);
			assertTrue(xml.contains("EntityType=\"other.Widget\" Name=\"Widget\"")
					&& xml.contains("EntityType=\"webshop.Product\" Name=\"Product\""),
					"both packages' sets live in it, each typed by its own namespace: " + xml);
			assertTrue(xml.indexOf("EntityContainer Name=") < xml.indexOf("Namespace=\"webshop\""),
					"hosted by the first configured package's schema: " + xml);
			assertTrue(xml.contains("Path=\"product\" Target=\"Product\""),
					"the cross-package navigation is bound: " + xml);

			String json = get("/$metadata", Map.of("$format", "json")).body().replaceAll("\\s", "");
			assertEquals(1, occurrences(json, "\"$Kind\":\"EntityContainer\""), json);
			assertTrue(json.contains("\"$EntityContainer\":\"other.DefaultContainer\""), json);
		} finally {
			servlet.removeEPackage(other);
			servlet.activate(Map.of());
		}
	}

	private static int occurrences(String text, String part) {
		int count = 0;
		for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
			count++;
		}
		return count;
	}

	@Test
	@DisplayName("odata.model.entitysets: only the listed sets exist, under their configured names")
	void entitySetAllowlist() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		servlet.activate(Map.of("odata.model.entitysets",
				new String[] { "Products=" + pkg.getNsURI() + "#Product" }));

		Response collection = get("/Products", Map.of());
		assertEquals(200, collection.status(), collection.body());
		assertTrue(collection.body().contains("\"name\":\"Milk\""), collection.body());
		assertTrue(collection.body().contains("$metadata#Products\""),
				"the context URL names the configured set: " + collection.body());
		assertEquals(404, get("/Product", Map.of()).status(), "the type name is no set name any more");
		assertEquals(404, get("/Category", Map.of()).status(), "an unlisted set is a 404");

		Response serviceDoc = get("/", Map.of());
		assertTrue(serviceDoc.body().contains("\"name\":\"Products\""), serviceDoc.body());
		assertFalse(serviceDoc.body().contains("\"name\":\"Category\""),
				"the service document lists only the published sets: " + serviceDoc.body());

		Response metadata = get("/$metadata", Map.of());
		assertTrue(metadata.body().contains("EntitySet EntityType=\"webshop.Product\" Name=\"Products\""), metadata.body());
		assertFalse(metadata.body().contains("EntityType=\"webshop.Category\" Name=\"Category\""),
				"the container describes only the published sets: " + metadata.body());
		assertTrue(metadata.body().contains("EntityType Name=\"Category\""),
				"types stay in the schema — navigation properties reference them: " + metadata.body());
		assertFalse(metadata.body().contains("Target=\"Category\""),
				"no navigation binding onto a set that does not exist: " + metadata.body());

		servlet.activate(Map.of());
		assertEquals(200, get("/Product", Map.of()).status(), "unconfigured again: every set is back");
	}

	@Test
	@DisplayName("multipart $batch reduces absolute URLs against the root it is mounted at, whatever its depth")
	void multipartBatchUnderDeepServiceRoot() throws Exception {
		servlet.activate(Map.of()); // default limits — the multipart envelope exceeds the tiny test cap
		servletRoot = "/sap/opu/odata/shop";
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		String body = "--b\r\n"
				+ "Content-Type: application/http\r\n\r\n"
				+ "GET http://host:8080/sap/opu/odata/shop/Product('p1')?$select=name HTTP/1.1\r\n"
				+ "Accept: application/json\r\n\r\n\r\n"
				+ "--b--\r\n";
		Response result = callWrite("POST", "/$batch", body, "multipart/mixed; boundary=b");
		assertEquals(200, result.status(), result.body());
		assertTrue(result.body().contains("HTTP/1.1 200"), "the part resolved to Product('p1'): " + result.body());
		assertTrue(result.body().contains("\"name\":\"Milk\""), result.body());
	}

	@Test
	@DisplayName("backends are consulted by service.ranking: a higher-ranked backend overrides one that claims the type")
	void backendSelectionHonoursServiceRanking() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		QueryService ranked = new QueryService() {
			@Override
			public boolean supports(EClass entityType) {
				return entityType == productClass;
			}

			@Override
			public QueryResult execute(EntityQuery query) {
				return new QueryResult(List.of(product("r1", "Ranked", "9.99", null)), 1);
			}
		};
		QueryService unranked = new QueryService() {
			@Override
			public boolean supports(EClass entityType) {
				return entityType == productClass;
			}

			@Override
			public QueryResult execute(EntityQuery query) {
				return new QueryResult(List.of(product("u1", "Unranked", "0.01", null)), 1);
			}
		};
		servlet.bindQueryService(unranked, Map.of()); // arrives after the fixture backend: equal ranking, later
		assertTrue(get("/Product", Map.of()).body().contains("\"Milk\""),
				"equal ranking: the first bound backend keeps the type");

		servlet.bindQueryService(ranked, Map.of("service.ranking", 10));
		assertTrue(get("/Product", Map.of()).body().contains("\"Ranked\""),
				"a higher ranking arriving later takes the type over");

		servlet.unbindQueryService(ranked);
		assertTrue(get("/Product", Map.of()).body().contains("\"Milk\""), "and hands it back when gone");
		servlet.unbindQueryService(unranked);
	}

	@Test
	@DisplayName("$metadata?$format=json serves CSDL JSON; the default stays CSDL XML")
	void metadataAsCsdlJson() throws Exception {
		Response json = get("/$metadata", Map.of("$format", "json"));
		assertEquals(200, json.status(), json.body());
		assertTrue(json.body().contains("\"$Version\""), "CSDL JSON document: " + json.body());
		assertTrue(json.body().replaceAll("\\s", "").contains("\"$Kind\":\"EntityType\""), json.body());
		assertTrue(json.body().contains("\"$EntityContainer\""), json.body());
		assertTrue(json.body().contains("@Org.OData.Core.V1.ODataVersions"),
				"container annotations survive into JSON: " + json.body());

		Response xml = get("/$metadata", Map.of());
		assertTrue(xml.body().contains("<") && xml.body().contains("EntityType"),
				"default remains CSDL XML: " + xml.body().substring(0, Math.min(120, xml.body().length())));
	}

	@Test
	@DisplayName("$batch (JSON): sub-requests dispatch through the normal pipeline; results are collected in order")
	void jsonBatch() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		String batch = """
				{"requests":[
				  {"id":"r1","method":"GET","url":"Product"},
				  {"id":"r2","method":"GET","url":"Product('p1')"}
				]}""";
		Response res = callWrite("POST", "/$batch", batch, "application/json");
		assertEquals(200, res.status(), res.body());

		tools.jackson.databind.JsonNode responses =
				new tools.jackson.databind.ObjectMapper().readTree(res.body()).get("responses");
		assertEquals(2, responses.size(), res.body());
		assertEquals("r1", responses.get(0).get("id").asString());
		assertEquals(200, responses.get(0).get("status").asInt());
		assertEquals("r2", responses.get(1).get("id").asString());
		assertEquals(200, responses.get(1).get("status").asInt());
		assertTrue(responses.get(1).toString().contains("Milk"), res.body());
	}

	@Test
	@DisplayName("$batch: a request whose dependsOn predecessor failed is short-circuited to 424")
	void jsonBatchFailedDependency() throws Exception {
		backendResult = List.of();
		String batch = """
				{"requests":[
				  {"id":"a","method":"GET","url":"NoSuchSet"},
				  {"id":"b","method":"GET","url":"Product","dependsOn":["a"]}
				]}""";
		Response res = callWrite("POST", "/$batch", batch, "application/json");
		assertEquals(200, res.status(), res.body());

		tools.jackson.databind.JsonNode responses =
				new tools.jackson.databind.ObjectMapper().readTree(res.body()).get("responses");
		assertTrue(responses.get(0).get("status").asInt() >= 400, res.body());
		assertEquals(424, responses.get(1).get("status").asInt(), res.body());
	}

	@Test
	@DisplayName("$batch rejects unknown payload formats with 415 (JSON and multipart are accepted)")
	void batchRejectsUnknownFormat() throws Exception {
		Response res = callWrite("POST", "/$batch", "not a batch", "text/plain");
		assertEquals(415, res.status(), res.body());
	}

	@Test
	@DisplayName("$batch: the operation cap rejects an oversized batch with 400 (amplification-DoS guard)")
	void batchOperationCapRejectsOversized() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		servlet.activate(Map.of("odata.max.batch.operations", "3"));

		assertEquals(200, callWrite("POST", "/$batch", batchOf(3), "application/json").status(),
				"exactly the cap is allowed");
		Response over = callWrite("POST", "/$batch", batchOf(4), "application/json");
		assertEquals(400, over.status(), over.body());
		assertFalse(over.body().contains("Exception"), over.body());
	}

	@Test
	@DisplayName("$batch: a non-positive cap disables the guard (documented foot-gun)")
	void batchOperationCapDisabled() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		servlet.activate(Map.of("odata.max.batch.operations", "0"));
		assertEquals(200, callWrite("POST", "/$batch", batchOf(25), "application/json").status(),
				"cap <= 0 means unbounded — the guard is intentionally off");
	}

	@Test
	@DisplayName("$batch: an orchestration failure answers a sanitized 500 and rolls back the group")
	void batchOrchestrationFailureIsSanitized() throws Exception {
		AtomicBoolean begun = new AtomicBoolean(false);
		AtomicBoolean rolledBack = new AtomicBoolean(false);
		// a transactional write service whose commit() blows up during finalizeGroup — it supports
		// no type (the real create routes to the setUp service), it only exercises the group lifecycle
		servlet.addWriteService(new WriteService() {
			@Override
			public boolean supports(EClass entityType) {
				return false; // the real create routes to the setUp service; this only runs the group
			}

			@Override
			public EObject create(EClass entityType, EObject entity) {
				throw new UnsupportedOperationException();
			}

			@Override
			public WriteResult update(EClass entityType, String rawKey, EObject payload, boolean replace) {
				throw new UnsupportedOperationException();
			}

			@Override
			public boolean delete(EClass entityType, String rawKey) {
				throw new UnsupportedOperationException();
			}

			@Override
			public boolean transactional() {
				return true;
			}

			@Override
			public void begin() {
				begun.set(true);
			}

			@Override
			public void commit() {
				throw new IllegalStateException("commit boom: sensitive internal detail");
			}

			@Override
			public void rollback() {
				rolledBack.set(true);
			}
		});

		String batch = """
				{"requests":[
				  {"id":"w1","atomicityGroup":"g1","method":"POST","url":"Product",
				   "headers":{"Content-Type":"application/json"},
				   "body":{"id":"x","name":"Y","price":1.0}}
				]}""";
		Response res = callWrite("POST", "/$batch", batch, "application/json");

		assertEquals(500, res.status(), res.body());
		assertTrue(begun.get(), "the transactional group was begun");
		assertTrue(rolledBack.get(), "the half-open group was rolled back after the failure");
		assertFalse(res.body().contains("commit boom"), "internal detail must not leak: " + res.body());
		assertFalse(res.body().contains("IllegalStateException"), res.body());
	}

	/** A JSON batch envelope with {@code n} independent GET sub-requests. */
	private static String batchOf(int n) {
		StringBuilder sb = new StringBuilder("{\"requests\":[");
		for (int i = 0; i < n; i++) {
			sb.append(i == 0 ? "" : ",")
					.append("{\"id\":\"r").append(i).append("\",\"method\":\"GET\",\"url\":\"Product\"}");
		}
		return sb.append("]}").toString();
	}

	@SuppressWarnings("unchecked")
	@Test
	@DisplayName("query options on a navigation path: $filter/$top/$count on the collection; $orderby → 501")
	void navigationPathQueryOptions() throws Exception {
		EClass reviewClass = EcoreHelper.getEClass(pkg, "Review");
		EObject great = pkg.getEFactoryInstance().create(reviewClass);
		great.eSet(reviewClass.getEStructuralFeature("stars"), 5);
		great.eSet(reviewClass.getEStructuralFeature("comment"), "great");
		EObject poor = pkg.getEFactoryInstance().create(reviewClass);
		poor.eSet(reviewClass.getEStructuralFeature("stars"), 2);
		poor.eSet(reviewClass.getEStructuralFeature("comment"), "poor");
		EObject milk = product("p1", "Milk", "1.20", null);
		((List<EObject>) milk.eGet(productClass.getEStructuralFeature("reviews")))
				.addAll(List.of(great, poor));
		backendResult = List.of(milk);

		Response filtered = get("/Product('p1')/reviews", Map.of("$filter", "stars ge 4"));
		assertEquals(200, filtered.status(), filtered.body());
		assertTrue(filtered.body().contains("great"), filtered.body());
		assertFalse(filtered.body().contains("poor"), "$filter trims the navigation collection");

		assertEquals("1", get("/Product('p1')/reviews/$count", Map.of("$filter", "stars ge 4"))
				.body().trim(), "$count is of the FILTERED collection");

		Response ordered = get("/Product('p1')/reviews", Map.of("$orderby", "stars desc"));
		assertEquals(200, ordered.status(), ordered.body());
		assertTrue(ordered.body().indexOf("great") < ordered.body().indexOf("poor"),
				"$orderby stars desc puts the 5-star review first: " + ordered.body());

		Response selected = get("/Product('p1')/reviews", Map.of("$select", "stars"));
		assertEquals(200, selected.status(), selected.body());
		assertTrue(selected.body().contains("\"stars\":5"), selected.body());
		assertFalse(selected.body().contains("comment"), "$select projects the walked collection: "
				+ selected.body());
	}

	@Test
	@DisplayName("$search synthesizes a contains-predicate over string properties (no longer 501)")
	void searchOption() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		Response found = get("/Product", Map.of("$search", "Milk"));
		assertEquals(200, found.status(), found.body());

		// the synthesized predicate actually implements search semantics
		OclEvaluator evaluator = new OclEvaluator();
		assertTrue(evaluator.matchesNullSafe(lastQuery.get().filter(),
				product("p1", "Milk", "1.20", null)), "$search matches by a string property");
		assertFalse(evaluator.matchesNullSafe(lastQuery.get().filter(),
				product("p2", "Cheese", "2.00", null)), "a non-matching entity is excluded");

		// $search AND $filter combine
		Response combined = get("/Product", Map.of("$search", "Milk", "$filter", "price lt 3.00"));
		assertEquals(200, combined.status(), combined.body());
		assertEquals("and", ((OperationCallExp) lastQuery.get().filter()).getName(),
				"$filter and $search combine with a conjunction");
	}

	@Test
	@DisplayName("$search matches case-insensitively, and a null property stays excluded (#40)")
	void searchIsCaseInsensitive() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		OclEvaluator evaluator = new OclEvaluator();
		EObject milk = product("p1", "Milk", "1.20", null);

		// a lower-case term finds the capitalized value — the whole point of #40
		assertEquals(200, get("/Product", Map.of("$search", "milk")).status());
		assertTrue(evaluator.matchesNullSafe(lastQuery.get().filter(), milk),
				"$search=milk matches 'Milk'");

		// and an upper-case one does too: the fold is applied to BOTH sides, not just the term
		assertEquals(200, get("/Product", Map.of("$search", "MILK")).status());
		assertTrue(evaluator.matchesNullSafe(lastQuery.get().filter(), milk),
				"$search=MILK matches 'Milk'");
		assertFalse(evaluator.matchesNullSafe(lastQuery.get().filter(),
				product("p2", "Cheese", "2.00", null)), "a non-matching entity stays excluded");

		// 3VL is unchanged by the added function call: tolower(null) is UNKNOWN, not an error
		assertFalse(evaluator.matchesNullSafe(lastQuery.get().filter(),
				product("p3", null, "3.00", null)), "a null string property excludes the row");
	}

	@Test
	@DisplayName("$compute adds a computed property to each entity (no longer 501)")
	void computeOption() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		Response result = get("/Product", Map.of("$compute", "price mul 2 as doublePrice"));
		assertEquals(200, result.status(), result.body());
		assertTrue(result.body().contains("\"doublePrice\":2.40"),
				"the computed property is spliced into the entity: " + result.body());
		assertTrue(result.body().contains("\"Milk\""), "the original properties remain");
	}

	@Test
	@DisplayName("$compute alias is referable in $filter (inlined to real props), $orderby, $select")
	void computeAliasInOptions() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		// $filter references the alias → the backend receives the INLINED expression (no alias variable)
		Response filtered = get("/Product",
				Map.of("$compute", "price mul 2 as doublePrice", "$filter", "doublePrice gt 2"));
		assertEquals(200, filtered.status(), filtered.body());
		OclExpression pushed = lastQuery.get().filter();
		assertEquals(">", ((OperationCallExp) pushed).getName());
		assertFalse(mentionsVariable(pushed),
				"the $compute alias is inlined to real properties, not pushed as a variable");
		assertTrue(filtered.body().contains("\"doublePrice\":2.40"), filtered.body());

		// $orderby references the alias → parses (no 400); the pushed sort key is inlined too
		Response ordered = get("/Product",
				Map.of("$compute", "price mul 2 as doublePrice", "$orderby", "doublePrice desc"));
		assertEquals(200, ordered.status(), ordered.body());
		assertFalse(mentionsVariable(lastQuery.get().orderBy().get(0).expression()),
				"the $orderby alias is inlined too");

		// $select mixes a real property and the alias — only those two appear
		Response projected = get("/Product",
				Map.of("$compute", "price mul 2 as doublePrice", "$select", "name,doublePrice"));
		assertEquals(200, projected.status(), projected.body());
		assertTrue(projected.body().contains("\"name\":\"Milk\""), projected.body());
		assertTrue(projected.body().contains("\"doublePrice\":2.40"), projected.body());
		assertFalse(projected.body().contains("\"price\""), "price is not selected: " + projected.body());
	}

	@Test
	@DisplayName("entity-space $apply=compute(...) is served on the entity path, not as rows (#44)")
	void applyComputeInEntitySpace() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		// same request as $compute, in $apply spelling: an entity collection with an extra member
		Response result = get("/Product", Map.of("$apply", "compute(price mul 2 as doublePrice)"));
		assertEquals(200, result.status(), result.body());
		assertTrue(result.body().contains("\"doublePrice\":2.40"),
				"the computed member is spliced into the entity: " + result.body());
		assertTrue(result.body().contains("\"Milk\""), "the entity keeps its own properties");
		assertFalse(result.body().contains("\"@odata.context\":null"), result.body());

		// the alias is inlined into $filter, so the predicate still pushes down
		Response filtered = get("/Product", Map.of("$apply", "compute(price mul 2 as doublePrice)",
				"$filter", "doublePrice gt 2"));
		assertEquals(200, filtered.status(), filtered.body());
		assertFalse(mentionsVariable(lastQuery.get().filter()),
				"the alias is inlined to real properties, not pushed as a variable");

		// $select and $expand are legal here — the row path refuses them because rows are not
		// entities, and this result is entities
		Response projected = get("/Product", Map.of("$apply", "compute(price mul 2 as doublePrice)",
				"$select", "name,doublePrice"));
		assertEquals(200, projected.status(), projected.body());
		assertTrue(projected.body().contains("\"doublePrice\":2.40"), projected.body());
		assertFalse(projected.body().contains("\"price\""), projected.body());

		// two alias scopes in one response would be ambiguous — refused, not silently merged
		assertEquals(400, get("/Product", Map.of("$apply", "compute(price mul 2 as doublePrice)",
				"$compute", "price mul 3 as triplePrice")).status());
	}

	@Test
	@DisplayName("a pipeline that leaves the entity shape still takes the row path")
	void applyWithGroupingStaysOnTheRowPath() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		// grouping produces rows, so $select stays refused there — the guard the entity-space
		// route must not lift for pipelines that really transform the shape
		Response grouped = get("/Product", Map.of("$apply",
				"groupby((name),aggregate(price with sum as total))", "$select", "name"));
		assertEquals(400, grouped.status(), grouped.body());
	}

	private static boolean mentionsVariable(OclExpression expression) {
		if (expression instanceof org.eclipse.fennec.m2x.model.ocl.VariableExp) {
			return true;
		}
		for (var it = expression.eAllContents(); it.hasNext();) {
			if (it.next() instanceof org.eclipse.fennec.m2x.model.ocl.VariableExp) {
				return true;
			}
		}
		return false;
	}

	@Test
	@DisplayName("unbound action import: POST with a JSON parameter body, void → 204")
	void unboundActionImport() throws Exception {
		AtomicReference<String> touched = new AtomicReference<>();
		servlet.addOperationHandler(new ODataOperationHandler() {
			@Override
			public boolean handles(String qualifiedOperationName) {
				return qualifiedOperationName.endsWith(".touch");
			}

			@Override
			public Object invoke(org.eclipse.emf.ecore.EOperation operation, EObject boundInstance,
					Map<String, Object> parameters) {
				touched.set(String.valueOf(parameters.get("id")));
				return null; // void action
			}
		});
		Response result = callWrite("POST", "/touch", "{\"id\":\"p1\"}", "application/json");
		assertEquals(204, result.status(), result.body());
		assertEquals("p1", touched.get(), "the body parameter reached the handler");
	}

	@Test
	@DisplayName("$orderby parses to typed IR that reaches the backend; unknown property → 400")
	void orderByReachesBackendOrFails() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		Response ok = get("/Product", Map.of("$orderby", "name desc"));
		assertEquals(200, ok.status(), ok.body());
		List<OrderBySegment> orderBy = lastQuery.get().orderBy();
		assertEquals(1, orderBy.size(), "the $orderby segment reaches the backend as IR");
		assertFalse(orderBy.get(0).ascending(), "the desc direction is carried through");
		// ABNF parse-or-fail (13.1.2): an unknown property is a 400 at the parser, never ignored
		assertEquals(400, get("/Product", Map.of("$orderby", "nosuchprop")).status());
	}

	@Test
	@DisplayName("deep insert: nested containment children in one POST body reach the write backend")
	void deepInsertContainmentChildren() throws Exception {
		Response created = callWrite("POST", "/Product",
				"{\"id\":\"n1\",\"name\":\"Milk\","
						+ "\"reviews\":[{\"id\":\"r1\",\"stars\":5},{\"id\":\"r2\",\"stars\":4}]}",
				"application/json");
		assertEquals(201, created.status(), created.body());
		EObject payload = lastWritePayload.get();
		assertNotNull(payload, "the created entity reached the write backend");
		List<?> reviews = (List<?>) payload.eGet(productClass.getEStructuralFeature("reviews"));
		assertEquals(2, reviews.size(),
				"both nested containment children are decoded and handed to the backend (13.1.1/32)");
	}

	@Test
	@DisplayName("4.01: option names are case-insensitive and the $ prefix is optional")
	void optionNames401() throws Exception {
		EObject milk = product("p1", "Milk", "1.20", null);
		backendResult = List.of(milk);

		Response prefixless = get("/Product", Map.of("filter", "price lt 3.00"));
		assertEquals(200, prefixless.status(), prefixless.body());
		assertEquals("<", ((OperationCallExp) lastQuery.get().filter()).getName(),
				"prefix-less 'filter' resolves to $filter");

		lastQuery.set(null);
		Response upperCase = get("/Product", Map.of("$FILTER", "price lt 3.00", "TOP", "5"));
		assertEquals(200, upperCase.status(), upperCase.body());
		assertEquals("<", ((OperationCallExp) lastQuery.get().filter()).getName());
		assertEquals(6, lastQuery.get().top(), "TOP resolves to $top (page + peek row)");

		assertEquals(200, get("/Product", Map.of("x-trace-id", "abc123")).status(),
				"custom query options (no $, no option name) are ignored (11.2.12)");
		assertEquals(501, get("/Product", Map.of("SCHEMAVERSION", "1")).status(),
				"the whitelist normalizes too: SCHEMAVERSION = $schemaversion → 501");
	}

	@Test
	@DisplayName("4.01: @parameter aliases feed $filter; unresolved aliases are client errors")
	void parameterAliases() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response aliased = get("/Product", Map.of("$filter", "name eq @wanted", "@wanted", "'Milk'"));
		assertEquals(200, aliased.status(), aliased.body());
		assertEquals("=", ((OperationCallExp) lastQuery.get().filter()).getName(),
				"the alias value was expanded into the expression");

		Response unresolved = get("/Product", Map.of("$filter", "name eq @missing"));
		assertEquals(400, unresolved.status());
		assertTrue(unresolved.body().contains("unresolved parameter alias"), unresolved.body());

		Response hostileValue = get("/Product",
				Map.of("$filter", "name eq @a", "@a", "((((((((((((((((((((1"));
		assertEquals(400, hostileValue.status(), "alias values pass the pre-parse limits");
	}

	@Test
	@DisplayName("derived types ([OData-URL] 4.11): set cast filters + re-types the options, "
			+ "keyed cast checks the instance, minimal metadata carries #Ns.Type")
	void derivedTypeCasts() throws Exception {
		EClass discounted = EcoreHelper.getEClass(pkg, "DiscountedProduct");
		EObject sale = pkg.getEFactoryInstance().create(discounted);
		sale.eSet(discounted.getEStructuralFeature("id"), "d1");
		sale.eSet(discounted.getEStructuralFeature("name"), "SaleMilk");
		sale.eSet(discounted.getEStructuralFeature("discount"), 20);
		EObject milk = product("p1", "Milk", "1.20", null);
		backendResult = List.of(milk, sale);

		// set-level cast: only derived instances; the DERIVED type is the option context
		Response cast = get("/Product/webshop.DiscountedProduct", Map.of("$filter", "discount gt 10"));
		assertEquals(200, cast.status(), cast.body());
		assertTrue(cast.body().contains("SaleMilk"), cast.body());
		assertFalse(cast.body().contains("\"Milk\""), "base instances filtered out: " + cast.body());
		assertTrue(cast.body().contains("$metadata#Product/webshop.DiscountedProduct"),
				"context URL names the cast: " + cast.body());
		assertEquals(discounted, lastQuery.get().castType(), "cast reaches the backend as IR");
		assertEquals(400, get("/Product", Map.of("$filter", "discount gt 10")).status(),
				"derived property is NOT addressable without the cast");

		// un-cast payload: the derived instance must carry the #Ns.Type discriminator
		Response plain = get("/Product", Map.of());
		assertTrue(plain.body().contains("\"@odata.type\":\"#webshop.DiscountedProduct\""),
				plain.body());
		assertFalse(plain.body().contains("\"@odata.type\":\"#webshop.Product\""),
				"non-derived instances stay discriminator-free (minimal metadata)");

		// keyed cast: instance of the type → entity (no discriminator, type is in the context)
		backendResult = List.of(sale);
		Response keyed = get("/Product/webshop.DiscountedProduct('d1')", Map.of());
		assertEquals(200, keyed.status(), keyed.body());
		assertTrue(keyed.body().contains("#Product/webshop.DiscountedProduct/$entity"), keyed.body());
		assertFalse(keyed.body().contains("@odata.type"), keyed.body());

		// keyed cast on a base instance → 404; unknown/unrelated type → 404
		backendResult = List.of(milk);
		assertEquals(404, get("/Product/webshop.DiscountedProduct('p1')", Map.of()).status());
		assertEquals(404, get("/Product/webshop.NoSuchType", Map.of()).status());
		assertEquals(404, get("/Product/webshop.Category", Map.of()).status(),
				"cast to a non-derived type identifies nothing");
	}

	@Test
	@DisplayName("#112: a navigation named in $select AND $expand is written in full")
	void selectedAndExpandedNavigation() throws Exception {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		dairy.eSet(categoryClass.getEStructuralFeature("name"), "Dairy");
		backendResult = List.of(product("p1", "Milk", "1.20", dairy));

		Response both = get("/Product", Map.of("$select", "name,category", "$expand", "category"));
		assertEquals(200, both.status(), both.body());
		assertTrue(both.body().contains("\"name\":\"Dairy\""), "expanded in full: " + both.body());
		assertFalse(both.body().contains("_ref"), "no proxy form: " + both.body());
		assertFalse(both.body().contains("\"price\""), "unselected root property pruned");
	}

	@Test
	@DisplayName("4.01: nested $select prunes structured values recursively")
	void nestedSelect() throws Exception {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		dairy.eSet(categoryClass.getEStructuralFeature("name"), "Dairy");
		backendResult = List.of(product("p1", "Milk", "1.20", dairy));

		Response nested = get("/Product", Map.of(
				"$expand", "category", "$select", "name,category($select=name)"));
		assertEquals(200, nested.status(), nested.body());
		assertTrue(nested.body().contains("\"Milk\"") && nested.body().contains("\"Dairy\""),
				nested.body());
		assertFalse(nested.body().contains("\"price\""), "unselected root property pruned");
		assertTrue(nested.body().contains("\"id\":\"c1\""), "nested key survives the sub-select");

		// nested select on a containment (reviews) without $expand
		Response containment = get("/Product", Map.of("$select", "reviews($select=stars)"));
		assertEquals(200, containment.status(), containment.body());

		// recognized-but-unsupported and malformed nested options fail the request
		assertEquals(400, get("/Product",
				Map.of("$select", "category($filter=name eq 'x')")).status(),
				"$filter inside $select needs a COLLECTION-valued property");
		assertEquals(400, get("/Product", Map.of("$select", "name($select=x)")).status(),
				"nested select on a primitive property");
		assertEquals(400, get("/Product", Map.of("$select", "category($select=nosuch)")).status(),
				"unknown nested property");
		assertEquals(400, get("/Product", Map.of("$select", "category($select=name")).status(),
				"unbalanced parentheses");
	}

	@Test
	@DisplayName("$filter on selected collections ([OData-URL] 5.1.3, 4.01 Advanced §13.2.3/5.1)")
	void selectFilters() throws Exception {
		EClass reviewClass = EcoreHelper.getEClass(pkg, "Review");
		EObject great = pkg.getEFactoryInstance().create(reviewClass);
		great.eSet(reviewClass.getEStructuralFeature("stars"), 5);
		great.eSet(reviewClass.getEStructuralFeature("comment"), "great");
		EObject meh = pkg.getEFactoryInstance().create(reviewClass);
		meh.eSet(reviewClass.getEStructuralFeature("stars"), 2);
		meh.eSet(reviewClass.getEStructuralFeature("comment"), "meh");
		EObject milk = product("p1", "Milk", "1.20", null);
		@SuppressWarnings("unchecked")
		List<EObject> reviews = (List<EObject>) milk.eGet(productClass.getEStructuralFeature("reviews"));
		reviews.addAll(List.of(great, meh));
		@SuppressWarnings("unchecked")
		List<String> tags = (List<String>) milk.eGet(productClass.getEStructuralFeature("tags"));
		tags.addAll(List.of("sale", "new"));
		backendResult = List.of(milk);

		Response filtered = get("/Product", Map.of("$select", "name,reviews($filter=stars ge 4)"));
		assertEquals(200, filtered.status(), filtered.body());
		assertTrue(filtered.body().contains("\"great\""), filtered.body());
		assertFalse(filtered.body().contains("\"meh\""),
				"the nav-collection filter runs against the target type: " + filtered.body());

		Response combined = get("/Product",
				Map.of("$select", "reviews($select=comment;$filter=stars ge 4)"));
		assertEquals(200, combined.status(), combined.body());
		assertTrue(combined.body().contains("\"great\"") && !combined.body().contains("\"meh\""),
				combined.body());
		assertFalse(combined.body().contains("\"stars\""),
				"the sibling $select still projects: " + combined.body());

		Response primitive = get("/Product", Map.of("$select", "name,tags($filter=$it eq 'sale')"));
		assertEquals(200, primitive.status(), primitive.body());
		assertTrue(primitive.body().contains("\"sale\""), primitive.body());
		assertFalse(primitive.body().contains("\"new\""),
				"primitive-collection items are addressed as $it: " + primitive.body());
	}

	@Test
	@DisplayName("navigation walks send their prefix as prefetch path to the backend")
	void walkPrefetchReachesBackend() throws Exception {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		dairy.eSet(categoryClass.getEStructuralFeature("name"), "Dairy");
		backendResult = List.of(product("p1", "Milk", "1.20", dairy));

		assertEquals(200, get("/Product('p1')/category/name", Map.of()).status());
		assertEquals(List.of("category"), lastQuery.get().expandPaths(),
				"the walked navigation prefix is a prefetch hint for the backend");

		assertEquals(200, get("/Product('p1')/name", Map.of()).status());
		assertEquals(List.of(), lastQuery.get().expandPaths(),
				"attribute-only walks need no prefetch");

		assertEquals(200, get("/Product('p1')", Map.of("$expand", "category")).status());
		assertEquals(List.of("category"), lastQuery.get().expandPaths(),
				"$expand on a single entity is a prefetch hint too");
	}

	@Test
	@DisplayName("write path: POST 201+Location, PATCH/PUT 204 (201 on upsert), DELETE 204/404")
	void writePath() throws Exception {
		Response created = callWrite("POST", "/Product",
				"{\"id\":\"n1\",\"name\":\"New\"}", "application/json");
		assertEquals(201, created.status(), created.body());
		assertTrue(created.headers().get("Location").endsWith("/Product('n1')"),
				"Location is the edit URL: " + created.headers());
		assertEquals(created.headers().get("Location"), created.headers().get("OData-EntityId"));
		assertTrue(created.body().contains("\"@odata.context\"")
				&& created.body().contains("\"id\":\"n1\""), created.body());
		assertEquals("New", lastWritePayload.get()
				.eGet(productClass.getEStructuralFeature("name")),
				"the decoded payload reached the backend");

		assertEquals(204, callWrite("PATCH", "/Product('p1')",
				"{\"name\":\"Renamed\"}", "application/json").status());
		assertEquals("'p1'", lastWriteKey.get());
		assertEquals(Boolean.FALSE, lastReplace.get(), "PATCH merges");

		assertEquals(204, callWrite("PUT", "/Product('p1')",
				"{\"name\":\"Replaced\"}", "application/json").status());
		assertEquals(Boolean.TRUE, lastReplace.get(), "PUT replaces");

		upsertCreates = true;
		Response upserted = callWrite("PATCH", "/Product('u1')",
				"{\"id\":\"u1\",\"name\":\"Upserted\"}", "application/json");
		upsertCreates = false;
		assertEquals(201, upserted.status(), "upsert creating → 201 with Location");
		assertTrue(upserted.headers().get("Location").endsWith("/Product('u1')"));

		assertEquals(204, callWrite("DELETE", "/Product('p1')", null, null).status());
		deleteFound = false;
		assertEquals(404, callWrite("DELETE", "/Product('gone')", null, null).status());
		deleteFound = true;
	}

	@Test
	@DisplayName("Prefer return=: minimal → 204 on create; representation → 200 + entity on update")
	void preferReturn() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response minimal = callWrite("POST", "/Product", Map.of(),
				"{\"id\":\"n1\",\"name\":\"New\"}", "application/json",
				Map.of("Prefer", "return=minimal"));
		assertEquals(204, minimal.status(), minimal.body());
		assertEquals("return=minimal", minimal.headers().get("Preference-Applied"));
		assertTrue(minimal.headers().get("Location").endsWith("/Product('n1')"),
				minimal.headers().toString());

		Response representation = callWrite("PATCH", "/Product('p1')", Map.of(),
				"{\"name\":\"Renamed\"}", "application/json",
				Map.of("Prefer", "return=representation", "If-Match", "*"));
		assertEquals(200, representation.status(), representation.body());
		assertEquals("return=representation", representation.headers().get("Preference-Applied"));
		assertTrue(representation.body().contains("\"name\":\"Renamed\""), representation.body());
	}

	@Test
	@DisplayName("@odata.bind: payload bindings become reference operations after the write")
	void odataBindOnWrite() throws Exception {
		linkCalls.clear();
		Response created = callWrite("POST", "/Product",
				"{\"id\":\"n1\",\"name\":\"New\",\"category@odata.bind\":\"Category('c1')\"}",
				"application/json");
		assertEquals(201, created.status(), created.body());
		assertEquals(List.of("'n1'→category:'c1'"), linkCalls,
				"the created entity is linked to the bound target");
		assertEquals("New", lastWritePayload.get()
				.eGet(productClass.getEStructuralFeature("name")),
				"the bind member is stripped before decoding");

		linkCalls.clear();
		assertEquals(204, callWrite("PATCH", "/Product('p1')",
				"{\"name\":\"x\",\"reviews@odata.bind\":[\"Review('r1')\",\"Review('r2')\"]}",
				"application/json").status());
		assertEquals("'p1'", lastWriteKey.get(), "the update itself still ran");
		assertEquals(List.of("'p1'→reviews:'r1'", "'p1'→reviews:'r2'"), linkCalls,
				"collection binds link every target");

		assertEquals(400, callWrite("POST", "/Product",
				"{\"id\":\"n2\",\"nosuch@odata.bind\":\"Category('c1')\"}",
				"application/json").status(), "unknown navigation");
		assertEquals(400, callWrite("POST", "/Product",
				"{\"id\":\"n2\",\"name@odata.bind\":\"Category('c1')\"}",
				"application/json").status(), "attributes cannot be bound");
		assertEquals(400, callWrite("POST", "/Product",
				"{\"id\":\"n2\",\"category@odata.bind\":[\"Category('c1')\"]}",
				"application/json").status(), "array bind on a single-valued navigation");
		assertEquals(400, callWrite("POST", "/Product",
				"{\"id\":\"n2\",\"reviews@odata.bind\":\"Review('r1')\"}",
				"application/json").status(), "single bind on a collection navigation");
		assertEquals(400, callWrite("POST", "/Product",
				"{\"id\":\"n2\",\"category@odata.bind\":\"Review('r1')\"}",
				"application/json").status(), "target set must match the navigation's type");
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		assertEquals(400, callWrite("POST", "/Product('p1')/reviews", Map.of(),
				"{\"stars\":5,\"category@odata.bind\":\"Category('c1')\"}", "application/json",
				Map.of()).status(),
				"related-create payloads validate bindings against the CHILD type (Review"
						+ " has no such navigation; valid child bindings answer 501)");
		backendResult = List.of();
	}

	@Test
	@DisplayName("optimistic concurrency: ETag on GET, If-Match required/checked on writes")
	void etagPreconditions() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response fetched = get("/Product('p1')", Map.of());
		String etag = fetched.headers().get("ETag");
		assertTrue(etag != null && etag.startsWith("W/\""), "single GET serves a weak ETag: " + etag);

		assertEquals(428, callWrite("PATCH", "/Product('p1')",
				"{\"name\":\"x\"}", "application/json").status(),
				"existing entity carries an ETag → If-Match required");
		assertEquals(412, callWrite("PATCH", "/Product('p1')", Map.of(),
				"{\"name\":\"x\"}", "application/json", Map.of("If-Match", "W/\"outdated\"")).status(),
				"stale ETag → precondition failed");
		assertEquals(204, callWrite("PATCH", "/Product('p1')", Map.of(),
				"{\"name\":\"x\"}", "application/json", Map.of("If-Match", etag)).status(),
				"the served ETag matches");
		assertEquals(204, callWrite("DELETE", "/Product('p1')", Map.of(),
				null, null, Map.of("If-Match", "*")).status(), "star matches anything");

		backendResult = List.of(); // absent → upsert path, no precondition
		assertEquals(204, callWrite("PATCH", "/Product('new')",
				"{\"name\":\"x\"}", "application/json").status());
	}

	@Test
	@DisplayName("a backend failure during the If-Match read is a 500, never a silent precondition bypass")
	void preconditionNotBypassedOnBackendError() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		// the read backend that serves currentEntity() is momentarily broken
		backendFailure.set(new IllegalStateException("secret: jdbc://internal"));

		Response patched = callWrite("PATCH", "/Product('p1')", Map.of(),
				"{\"name\":\"x\"}", "application/json", Map.of("If-Match", "*"));
		assertEquals(500, patched.status(),
				"a broken read backend must fail the write, not skip optimistic concurrency");
		assertNull(lastWritePayload.get(), "the write must NOT have reached the backend on a bypass");
		assertFalse(patched.body().contains("secret"), "no internals leak: " + patched.body());
		backendFailure.set(null);
	}

	@Test
	@DisplayName("$filter nested in $expand is subject to the same pre-parse nesting guard")
	void expandNestedFilterHonoursLimits() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		// well under the length limit but far past the depth limit (8 in the test config)
		String bomb = "reviews($filter=" + "(".repeat(20) + "stars eq 5" + ")".repeat(20) + ")";
		assertEquals(400, get("/Product", Map.of("$expand", bomb)).status(),
				"the parser-bomb guard must cover $expand's nested $filter, not only top-level $filter");
	}

	@Test
	@DisplayName("control characters in a created entity key cannot split response headers")
	void createdKeyControlCharsEncoded() throws Exception {
		// JSON-escaped CR/LF: valid JSON whose decoded key value carries the control characters
		Response created = callWrite("POST", "/Product",
				"{\"id\":\"a\\r\\nb\",\"name\":\"x\"}", "application/json");
		assertEquals(201, created.status(), created.body());
		String location = created.headers().get("Location");
		assertNotNull(location, "created entity carries a Location");
		assertFalse(location.contains("\r") || location.contains("\n"),
				"no raw CR/LF may reach the Location header (response splitting): " + location);
		assertTrue(location.contains("%0D") && location.contains("%0A"),
				"control characters are percent-encoded: " + location);
		assertEquals(location, created.headers().get("OData-EntityId"));
	}

	@Test
	@DisplayName("$ref operations: PUT/POST link, DELETE unlink (with $id for collections)")
	void referenceOperations() throws Exception {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		backendResult = List.of(product("p1", "Milk", "1.20", dairy));

		assertEquals(204, callWrite("PUT", "/Product('p1')/category/$ref", Map.of(),
				"{\"@odata.id\":\"http://host/odata/Category('c9')\"}", "application/json",
				Map.of()).status());
		assertEquals("category:'c9'", lastLink.get(), "target key extracted from @odata.id");

		assertEquals(405, callWrite("POST", "/Product('p1')/category/$ref", Map.of(),
				"{\"@odata.id\":\"http://host/odata/Category('c9')\"}", "application/json",
				Map.of()).status(), "POST adds to collections, category is single-valued");

		assertEquals(204, callWrite("POST", "/Product('p1')/reviews/$ref", Map.of(),
				"{\"@odata.id\":\"http://host/odata/Review('r9')\"}", "application/json",
				Map.of()).status());
		assertEquals("reviews:'r9'", lastLink.get());

		assertEquals(400, callWrite("PUT", "/Product('p1')/category/$ref", Map.of(),
				"{\"@odata.id\":\"http://host/odata/Review('r1')\"}", "application/json",
				Map.of()).status(), "target set must match the navigation's type");

		assertEquals(204, callWrite("DELETE", "/Product('p1')/category/$ref", null, null).status());
		assertEquals("category:null", lastUnlink.get(), "single-valued clear");
		assertEquals(400, callWrite("DELETE", "/Product('p1')/reviews/$ref", null, null).status(),
				"collection removal requires $id");
		assertEquals(204, callWrite("DELETE", "/Product('p1')/reviews/$ref",
				Map.of("$id", "http://host/odata/Review('r2')"), null, null, Map.of()).status());
		assertEquals("reviews:'r2'", lastUnlink.get());

		assertEquals(204, callWrite("DELETE", "/Product('p1')/reviews('r3')/$ref",
				null, null).status(), "4.01: collection member removal by key in the URL");
		assertEquals("reviews:'r3'", lastUnlink.get());
		assertEquals(405, callWrite("PUT", "/Product('p1')/reviews('r3')/$ref", Map.of(),
				"{\"@odata.id\":\"x\"}", "application/json", Map.of()).status(),
				"keyed $ref segments only support DELETE");

		unlinkFound = false;
		assertEquals(404, callWrite("DELETE", "/Product('p1')/category/$ref", null, null).status());
		unlinkFound = true;

		backendResult = List.of();
		assertEquals(404, callWrite("DELETE", "/Product('gone')/category/$ref", null, null).status(),
				"reference writes on absent owners are 404");
	}

	@Test
	@DisplayName("#152: reference targets whose key contains '/' and ':' (IRI keys)")
	void referenceTargetsWithSlashInTheKey() throws Exception {
		String iri = "http://ex.org/dcat/datasets/air";
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		backendResult = List.of(product("p1", "Milk", "1.20", dairy));

		// the @odata.id this service writes itself, absolute and fed back verbatim
		assertEquals(204, callWrite("PUT", "/Product('p1')/category/$ref", Map.of(),
				"{\"@odata.id\":\"http://host/odata/Category('" + iri + "')\"}",
				"application/json", Map.of()).status());
		assertEquals("category:'" + iri + "'", lastLink.get(), "the key keeps its slashes");

		// the correctly percent-encoded spelling decodes to the SAME key
		assertEquals(204, callWrite("PUT", "/Product('p1')/category/$ref", Map.of(),
				"{\"@odata.id\":\"http://host/odata/"
						+ "Category('http%3A%2F%2Fex.org%2Fdcat%2Fdatasets%2Fair')\"}",
				"application/json", Map.of()).status());
		assertEquals("category:'" + iri + "'", lastLink.get(), "a payload target is decoded once");

		// relative to the service root, the canonical [OData-JSON] form
		assertEquals(204, callWrite("PUT", "/Product('p1')/category/$ref", Map.of(),
				"{\"@odata.id\":\"Category('" + iri + "')\"}", "application/json",
				Map.of()).status());
		assertEquals("category:'" + iri + "'", lastLink.get());

		// key-as-segment, which splitting on the last '/' could never recognise
		assertEquals(204, callWrite("PUT", "/Product('p1')/category/$ref", Map.of(),
				"{\"@odata.id\":\"http://host/odata/Category/c9\"}", "application/json",
				Map.of()).status());
		assertEquals("category:'c9'", lastLink.get());

		// a lone '%' is not an escape — a decode must not corrupt it
		assertEquals(204, callWrite("PUT", "/Product('p1')/category/$ref", Map.of(),
				"{\"@odata.id\":\"Category('50%off')\"}", "application/json", Map.of()).status());
		assertEquals("category:'50%off'", lastLink.get());

		// a target below some OTHER root is not a resource of this service
		assertEquals(400, callWrite("PUT", "/Product('p1')/category/$ref", Map.of(),
				"{\"@odata.id\":\"http://host/elsewhere/Category('c9')\"}", "application/json",
				Map.of()).status(), "a foreign service root is refused, not guessed at");

		// @odata.bind: single-valued and collection-valued, encoded and verbatim
		linkCalls.clear();
		assertEquals(201, callWrite("POST", "/Product",
				"{\"id\":\"n1\",\"category@odata.bind\":"
						+ "\"Category('http%3A%2F%2Fex.org%2Fcat%2Fdairy')\"}",
				"application/json").status());
		assertEquals(List.of("'n1'→category:'http://ex.org/cat/dairy'"), linkCalls);

		linkCalls.clear();
		assertEquals(204, callWrite("PATCH", "/Product('p1')", Map.of(),
				"{\"name\":\"x\",\"reviews@odata.bind\":[\"Review('" + iri + "')\"]}",
				"application/json", Map.of("If-Match", "*")).status());
		assertEquals(List.of("'p1'→reviews:'" + iri + "'"), linkCalls);

		// DELETE …/$ref?$id=: the query string reaches us ALREADY decoded (the container, and
		// BatchHttpRequest inside a $batch) — decoding it again would eat a literal '%'
		assertEquals(204, callWrite("DELETE", "/Product('p1')/reviews/$ref",
				Map.of("$id", "http://host/odata/Review('" + iri + "')"), null, null,
				Map.of()).status());
		assertEquals("reviews:'" + iri + "'", lastUnlink.get());
		assertEquals(204, callWrite("DELETE", "/Product('p1')/reviews/$ref",
				Map.of("$id", "Review('50%off')"), null, null, Map.of()).status());
		assertEquals("reviews:'50%off'", lastUnlink.get(), "$id is not decoded a second time");
	}

	@Test
	@DisplayName("#153: emitted key literals are percent-encoded, and one entity-id per entity")
	void canonicalEntityIds() throws Exception {
		String iri = "http://ex.org/dcat/datasets/air#a b";
		String encoded = "http%3A%2F%2Fex.org%2Fdcat%2Fdatasets%2Fair%23a%20b";
		backendResult = List.of(product(iri, "Air", "1.00", null));

		// $ref: the canonical URL, now a legal OData URL ('/' and ':' are no pchar)
		Response refs = get("/Product/$ref", Map.of());
		assertTrue(refs.body().contains("{\"@odata.id\":\"Product('" + encoded + "')\"}"), refs.body());

		// full metadata: the SAME id — the codec can only write the raw key value
		Response full = call("GET", "/Product", Map.of(),
				"application/json;odata.metadata=full", null, Map.of());
		assertTrue(full.body().contains("\"@odata.id\":\"Product('" + encoded + "')\""), full.body());

		// minimal: omitted, and now correctly so — the entity-id IS the canonical URL
		assertFalse(get("/Product", Map.of()).body().contains("@odata.id"),
				"minimal omits an id the client can compute from the context URL");

		// a create answers with an edit URL a client can dereference
		Response created = callWrite("POST", "/Product",
				"{\"id\":\"" + iri + "\",\"name\":\"Air\"}", "application/json");
		assertEquals(201, created.status(), created.body());
		assertEquals("/odata/Product('" + encoded + "')", created.headers().get("Location"));
		assertEquals("/odata/Product('" + encoded + "')", created.headers().get("OData-EntityId"));

		// a delta removal id is a URL too
		registerDeltaService();
		deltaResult = new DeltaService.DeltaResult(List.of(),
				List.of(new DeltaService.Removal(Map.of("id", iri), DeltaService.REASON_DELETED)), "77");
		assertTrue(get("/Product", Map.of("$deltatoken", "42")).body()
				.contains("\"@id\":\"Product('" + encoded + "')\""));

		// and what the service emits resolves back to the key it was built from (#152)
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		assertEquals(204, callWrite("POST", "/Product('p1')/accessories/$ref", Map.of(),
				"{\"@odata.id\":\"Product('" + encoded + "')\"}", "application/json",
				Map.of()).status());
		assertEquals("accessories:'" + iri + "'", lastLink.get(), "the round trip is the identity");
	}

	@Test
	@DisplayName("#153: odata.entity.id=key publishes the model's own IRI key as the entity-id")
	void keyValueEntityIds() throws Exception {
		servlet.activate(Map.of("odata.entity.id", "key"));
		String iri = "http://ex.org/dcat/datasets/air";
		String encoded = "http%3A%2F%2Fex.org%2Fdcat%2Fdatasets%2Fair";
		backendResult = List.of(product(iri, "Air", "1.00", null));

		// $ref and full metadata carry the IRI itself
		assertTrue(get("/Product/$ref", Map.of()).body().contains("{\"@odata.id\":\"" + iri + "\"}"));
		Response full = call("GET", "/Product", Map.of(),
				"application/json;odata.metadata=full", null, Map.of());
		assertTrue(full.body().contains("\"@odata.id\":\"" + iri + "\""), full.body());

		// [OData-JSON] 4.5.8: minimal MUST state an id that is not the canonical URL
		assertTrue(get("/Product", Map.of()).body().contains("\"@odata.id\":\"" + iri + "\""),
				"the entity-id is not computable from the context URL any more");

		// a delta removal names the same id
		registerDeltaService();
		deltaResult = new DeltaService.DeltaResult(List.of(),
				List.of(new DeltaService.Removal(Map.of("id", iri), DeltaService.REASON_DELETED)), "77");
		assertTrue(get("/Product", Map.of("$deltatoken", "42")).body().contains("\"@id\":\"" + iri + "\""));

		// Location stays the EDIT URL, OData-EntityId becomes the entity-id ([OData-Protocol] 8.3.2)
		Response created = callWrite("POST", "/Product",
				"{\"id\":\"" + iri + "\",\"name\":\"Air\"}", "application/json");
		assertEquals(201, created.status(), created.body());
		assertEquals("/odata/Product('" + encoded + "')", created.headers().get("Location"));
		assertEquals(iri, created.headers().get("OData-EntityId"));

		// the IRI comes back as a reference target and resolves by key value — as does the
		// canonical URL, which stays addressable whatever the service publishes
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		assertEquals(204, callWrite("POST", "/Product('p1')/accessories/$ref", Map.of(),
				"{\"@odata.id\":\"" + iri + "\"}", "application/json", Map.of()).status());
		assertEquals("accessories:'" + iri + "'", lastLink.get());
		assertEquals(204, callWrite("POST", "/Product('p1')/accessories/$ref", Map.of(),
				"{\"@odata.id\":\"Product('" + encoded + "')\"}", "application/json",
				Map.of()).status());
		assertEquals("accessories:'" + iri + "'", lastLink.get());

		// a key that is no IRI cannot be an entity-id ([OData-Protocol] 4.1) — canonical URL, and
		// minimal says nothing again: a mixed model stays conformant per entity
		assertTrue(get("/Product/$ref", Map.of()).body().contains("{\"@odata.id\":\"Product('p1')\"}"));
		assertFalse(get("/Product", Map.of()).body().contains("@odata.id"));
	}

	@Test
	@DisplayName("related create and property-level writes")
	void relatedCreateAndPropertyWrites() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response related = callWrite("POST", "/Product('p1')/reviews",
				"{\"id\":\"r9\",\"stars\":5}", "application/json");
		assertEquals(201, related.status(), related.body());
		assertEquals("Review", lastRelated.get().eClass().getName(),
				"the payload decodes against the NAVIGATION TARGET type");

		assertEquals(204, callWrite("PATCH", "/Product('p1')/price", Map.of(),
				"{\"value\": 2.5}", "application/json", Map.of("If-Match", "*")).status());
		assertEquals(0, new BigDecimal("2.5").compareTo((BigDecimal) lastWritePayload.get()
				.eGet(productClass.getEStructuralFeature("price"))),
				"the value document became a typed payload");
		assertEquals("Milk", lastWritePayload.get().eGet(productClass.getEStructuralFeature("name")),
				"the current state travels along (replace-based property write)");
		assertEquals(Boolean.TRUE, lastReplace.get(),
				"property writes replace — a merge cannot express null/default in EMF terms");

		assertEquals(204, callWrite("DELETE", "/Product('p1')/name", Map.of(),
				null, null, Map.of("If-Match", "*")).status());
		assertFalse(lastWritePayload.get().eIsSet(productClass.getEStructuralFeature("name")),
				"DELETE property: unset in a REPLACE payload → resets to default/null (11.4.9.2)");

		assertEquals(405, callWrite("PATCH", "/Product('p1')/id", Map.of(),
				"{\"value\":\"other\"}", "application/json", Map.of("If-Match", "*")).status(),
				"the key property is immutable");
		assertEquals(400, callWrite("PATCH", "/Product('p1')/price", Map.of(),
				"{\"notvalue\": 1}", "application/json", Map.of("If-Match", "*")).status(),
				"property updates need a value document");
	}

	@Test
	@DisplayName("write path guards: media type, body size, malformed payloads, wrong targets")
	void writeGuards() throws Exception {
		assertEquals(415, callWrite("POST", "/Product", "{}", "text/plain").status(),
				"writes must be application/json");
		assertEquals(400, callWrite("POST", "/Product", "", "application/json").status(),
				"empty payload");
		assertEquals(400, callWrite("POST", "/Product", "{invalid json",
				"application/json").status(), "malformed payload");
		assertEquals(413, callWrite("POST", "/Product",
				"{\"name\":\"" + "x".repeat(300) + "\"}", "application/json").status(),
				"payload above the configured body limit");

		assertEquals(405, callWrite("POST", "/Product('p1')",
				"{}", "application/json").status(), "POST addresses the set");
		assertEquals(400, callWrite("PATCH", "/Product",
				"{}", "application/json").status(),
				"PATCH on a set is a collection update and needs the #$delta context");
		assertEquals(405, callWrite("POST", "/$metadata", "{}", "application/json").status());
		assertEquals(404, callWrite("POST", "/NoSuchSet", "{}", "application/json").status());
		assertEquals(404, callWrite("POST", "/Product('absent')/reviews",
				"{}", "application/json").status(), "related create needs an existing owner");
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		assertEquals(501, callWrite("PATCH", "/Product('p1')/category/name",
				"{\"value\":\"x\"}", "application/json").status(),
				"writes deeper than one segment are not implemented");
		backendResult = List.of();

		writeConflict = true;
		Response conflict = callWrite("POST", "/Product",
				"{\"id\":\"p1\",\"name\":\"Clone\"}", "application/json");
		writeConflict = false;
		assertEquals(409, conflict.status(), "key conflicts are 409, not 500");

		writeSupported = false;
		assertEquals(405, callWrite("POST", "/Product",
				"{\"id\":\"x\"}", "application/json").status(), "no writable backend → 405");
		writeSupported = true;
	}

	@Test
	@DisplayName("pushdown refusal: UnsupportedOperationException from the backend → 501")
	void backendRefusal() throws Exception {
		backendFailure.set(new UnsupportedOperationException("no pushdown for this construct"));
		Response response = get("/Product", Map.of("$filter", "price lt 3.00"));
		backendFailure.set(null);
		assertEquals(501, response.status(),
				"backends refuse loudly instead of answering wrongly");
		assertFalse(response.body().contains("no pushdown"), "internal message stays inside");
	}

	@Test
	@DisplayName("4.01: Prefer maxpagesize (with and without odata. prefix) caps the page")
	void preferMaxPageSize() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null),
				product("p2", "Cheese", "4.50", null), product("p3", "Bread", "2.80", null));

		Response paged = call("GET", "/Product", Map.of(), null, null,
				Map.of("Prefer", "odata.maxpagesize=2"));
		assertEquals(200, paged.status(), paged.body());
		assertFalse(paged.body().contains("\"Bread\""), "page capped at 2: " + paged.body());
		assertTrue(paged.body().contains("@odata.nextLink"), paged.body());
		assertEquals("odata.maxpagesize=2", paged.headers().get("Preference-Applied"),
				"the applied preference is echoed (8.2.8.7)");

		Response prefixless = call("GET", "/Product", Map.of(), null, null,
				Map.of("Prefer", "odata.track-changes-unknown, maxpagesize=2"));
		assertEquals(200, prefixless.status());
		assertFalse(prefixless.body().contains("\"Bread\""),
				"prefix-less preference name works too (13.2.1/4)");

		Response unaffected = call("GET", "/Product", Map.of(), null, null,
				Map.of("Prefer", "odata.maxpagesize=broken"));
		assertEquals(200, unaffected.status(), "malformed preference values are hints — ignored");
		assertTrue(unaffected.body().contains("\"Bread\""));
	}

	@Test
	@DisplayName("resource paths (ADR-0005): navigation, property, $value, $count segments")
	void resourcePaths() throws Exception {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		dairy.eSet(categoryClass.getEStructuralFeature("name"), "Dairy");
		EObject milk = product("p1", "Milk", "1.20", dairy);
		backendResult = List.of(milk);

		Response nav = get("/Product('p1')/category", Map.of());
		assertEquals(200, nav.status());
		assertTrue(nav.body().contains("\"Dairy\""), nav.body());

		Response property = get("/Product('p1')/name", Map.of());
		assertEquals(200, property.status());
		assertTrue(property.body().contains("\"value\":\"Milk\""), property.body());

		Response raw = get("/Product('p1')/name/$value", Map.of());
		assertEquals(200, raw.status());
		assertEquals("Milk", raw.body(), "raw $value is text/plain");

		Response nullValue = get("/Product('p1')/released/$value", Map.of());
		assertEquals(204, nullValue.status(), "null property → no content");

		Response enumValue = get("/Product('p1')/color/$value", Map.of());
		assertEquals("Red", enumValue.body(), "unset enum yields the EMF default literal");

		Response setCount = get("/Product/$count", Map.of());
		assertEquals(200, setCount.status());
		assertEquals("1", setCount.body(), "set count as text/plain");

		Response navCount = get("/Product('p1')/reviews/$count", Map.of());
		assertEquals("0", navCount.body(), "empty collection counts 0");

		assertEquals(404, get("/Product('p1')/nosuch", Map.of()).status(), "unknown segment");
		Response selected = get("/Product('p1')/category", Map.of("$select", "name"));
		assertEquals(200, selected.status(), selected.body());
		assertTrue(selected.body().contains("\"name\":\"Dairy\""), selected.body());
		assertEquals(400, get("/Product('p1')/name", Map.of("$select", "name")).status(),
				"$select on a primitive property is not applicable");
		assertEquals(501, get("/Product('p1')/category", Map.of("$compute", "name as n")).status(),
				"unimplemented query options on navigation paths → 501");
		assertEquals(404, get("/NoSet('x')/name", Map.of()).status());
	}

	@Test
	@DisplayName("#112: the context URL of a walked path names what it addresses")
	void walkedContextUrls() throws Exception {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		dairy.eSet(categoryClass.getEStructuralFeature("name"), "Dairy");
		EObject milk = product("p1", "Milk", "1.20", dairy);
		EObject butter = product("p2", "Butter", "2.10", dairy);
		@SuppressWarnings("unchecked")
		List<EObject> accessories = (List<EObject>) milk.eGet(productClass.getEStructuralFeature("accessories"));
		accessories.add(butter);
		backendResult = List.of(milk);

		Response single = get("/Product('p1')/category", Map.of());
		assertTrue(single.body().contains("$metadata#Category/$entity\""), single.body());
		Response collection = get("/Product('p1')/accessories", Map.of());
		assertTrue(collection.body().contains("$metadata#Product\""), collection.body());
		assertTrue(collection.body().contains("\"Butter\""), collection.body());
		Response property = get("/Product('p1')/name", Map.of());
		assertTrue(property.body().contains("$metadata#Product('p1')/name\""), property.body());
		Response viaNavigation = get("/Product('p1')/category/name", Map.of());
		assertTrue(viaNavigation.body().contains("$metadata#Category('c1')/name\""),
				"a property hangs off the last entity on the path: " + viaNavigation.body());
		Response contained = get("/Product('p1')/reviews", Map.of());
		assertTrue(contained.body().contains("$metadata#Product('p1')/reviews\""),
				"keyless contained values have no set: " + contained.body());

		Response expanded = get("/Product('p1')/accessories",
				Map.of("$select", "name", "$expand", "category($select=name)"));
		assertEquals(200, expanded.status(), expanded.body());
		assertTrue(expanded.body().contains("\"category\":{") && expanded.body().contains("\"Dairy\""),
				expanded.body());
		assertFalse(expanded.body().contains("\"price\""), "unselected: " + expanded.body());
	}

	@Test
	@DisplayName("#112: $select and $expand nest inside $expand, counts at every level")
	void nestedExpandOptions() throws Exception {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		dairy.eSet(categoryClass.getEStructuralFeature("name"), "Dairy");
		EObject milk = product("p1", "Milk", "1.20", null);
		EObject butter = product("p2", "Butter", "2.10", dairy);
		EObject cheese = product("p3", "Cheese", "5.00", dairy);
		accessoriesOf(milk).addAll(List.of(butter, cheese));
		accessoriesOf(butter).add(cheese);
		backendResult = List.of(milk);

		Response nested = get("/Product", Map.of("$select", "name",
				"$expand", "accessories($select=name;$orderby=name desc;$count=true;"
						+ "$expand=category($select=name),accessories($select=name;$count=true))"));
		assertEquals(200, nested.status(), nested.body());
		String body = nested.body();
		assertTrue(body.indexOf("\"Cheese\"") < body.indexOf("\"Butter\""), "$orderby inside: " + body);
		assertFalse(body.contains("\"price\""), "nested $select prunes the expanded entities: " + body);
		assertTrue(body.contains("\"category\":{\"id\":\"c1\",\"name\":\"Dairy\"}"),
				"nested $expand with its own $select: " + body);
		assertTrue(body.contains("\"accessories@odata.count\":2"), "first-level count: " + body);
		assertTrue(body.contains("\"accessories@odata.count\":1"), "second-level count: " + body);
		assertEquals(List.of("accessories", "accessories/category", "accessories/accessories"),
				lastQuery.get().expandPaths(), "the backend prefetches the nested paths");
		assertTrue(lastQuery.get().expand().get(0).isPlain(),
				"a navigation with deeper paths keeps its options in memory (ADR-0008)");

		assertEquals(400, get("/Product", Map.of("$expand", "accessories($select=nosuch)")).status());
		assertEquals(400, get("/Product", Map.of("$expand", "accessories($expand=nosuch)")).status());
		assertEquals(501, get("/Product", Map.of("$expand", "accessories($expand=category/$ref)"))
				.status(), "nested $ref expansion is not implemented");
		assertEquals(501, get("/Product", Map.of("$expand", "accessories($compute=price as p)"))
				.status());
	}

	@SuppressWarnings("unchecked")
	private List<EObject> accessoriesOf(EObject product) {
		return (List<EObject>) product.eGet(productClass.getEStructuralFeature("accessories"));
	}

	/** A SensorThings-like dummy profile (ADR-0010): the STA semantics live in emf.streaming. */
	private static final class TestProfile implements WireProfile {

		@Override
		public ControlNames controls() {
			return new ControlNames(null, null, "@iot.id", "@iot.selfLink", "@iot.navigationLink",
					"@iot.count", "@iot.nextLink");
		}

		@Override
		public boolean keyInBody(EClass type) {
			return false;
		}

		@Override
		public boolean absoluteLinks() {
			return true;
		}

		@Override
		public String propertyMember(EStructuralFeature property) {
			return property.getName();
		}

		@Override
		public Optional<String> serviceDocument(ServiceRoot root) {
			return Optional.of("{\"value\":[" + root.entitySets().stream()
					.map(set -> "{\"name\":\"" + set.name() + "\",\"url\":\"" + set.url() + "\"}")
					.collect(java.util.stream.Collectors.joining(",")) + "]}");
		}

		@Override
		public boolean structuredRawValue() {
			return true;
		}

		@Override
		public Optional<String> errorBody(int status, String message) {
			return Optional.of("{\"code\":" + status + ",\"message\":\"" + message + "\"}");
		}
	}

	private final TestProfile testProfile = new TestProfile();

	/** What DS does for a root configured with {@code wireProfile.target=(odata.wire.profile=sta)}. */
	private void speakProfile() {
		servlet.setWireProfile(testProfile);
		servlet.activate(Map.of("odata.max.top", "50",
				"odata.max.expression.length", "128", "odata.max.nesting.depth", "8",
				"odata.max.body.size", "256", "odata.base.url", "https://h.example/sta/v1.1/"));
	}

	private List<EObject> dairyProducts() {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		dairy.eSet(categoryClass.getEStructuralFeature("name"), "Dairy");
		return List.of(product("p1", "Milk", "1.20", dairy), product("p2", "Butter", "2.10", dairy));
	}

	@Test
	@DisplayName("ADR-0010: a profile renames the control information and links every entity")
	void wireProfileCollection() throws Exception {
		speakProfile();
		backendResult = dairyProducts();

		Response page = get("/Product", Map.of("$count", "true", "$top", "1"));
		assertEquals(200, page.status(), page.body());
		String body = page.body();
		assertFalse(body.contains("@odata."), "no OData control information: " + body);
		assertTrue(body.startsWith("{\"@iot.count\":"), "count first, no context: " + body);
		assertTrue(body.contains("\"value\":[{\"@iot.id\":\"p1\","
				+ "\"@iot.selfLink\":\"https://h.example/sta/v1.1/Product('p1')\","), body);
		assertFalse(body.contains("\"id\":\"p1\""), "the key is not a body property: " + body);
		assertTrue(body.contains("\"category@iot.navigationLink\":"
				+ "\"https://h.example/sta/v1.1/Product('p1')/category\""), body);
		assertTrue(body.contains("\"@iot.nextLink\":\"https://h.example/sta/v1.1/Product?$skip=1"),
				"absolute next link: " + body);

		Response expanded = get("/Product('p1')", Map.of("$expand", "category"));
		assertEquals(200, expanded.status(), expanded.body());
		assertTrue(expanded.body().startsWith("{\"@iot.id\":\"p1\""), "no context: " + expanded.body());
		assertTrue(expanded.body().contains("\"category\":{\"@iot.id\":\"c1\","
				+ "\"@iot.selfLink\":\"https://h.example/sta/v1.1/Category('c1')\""),
				"expanded entities are decorated too: " + expanded.body());

		Response navigated = get("/Product('p1')/category", Map.of());
		assertTrue(navigated.body().startsWith("{\"@iot.id\":\"c1\""), navigated.body());
	}

	@Test
	@DisplayName("#121 D4: under $select the control information behaves like properties (as FROST)")
	void wireProfileSelect() throws Exception {
		speakProfile();
		backendResult = dairyProducts();

		String nameOnly = get("/Product", Map.of("$select", "name")).body();
		assertTrue(nameOnly.contains("\"value\":[{\"name\":\"Milk\"}"), "only the name: " + nameOnly);

		String withKey = get("/Product", Map.of("$select", "id,name")).body();
		assertTrue(withKey.contains("{\"@iot.id\":\"p1\",\"name\":\"Milk\"}"), withKey);
		assertFalse(withKey.contains("@iot.selfLink"), "the self link is not tied to the key: " + withKey);

		Response self = get("/Product", Map.of("$select", "@iot.selfLink,name"));
		assertEquals(200, self.status(), self.body());
		assertTrue(self.body().contains("{\"@iot.selfLink\":\"https://h.example/sta/v1.1/Product('p1')\","
				+ "\"name\":\"Milk\"}"), self.body());

		String expandedOnly = get("/Product", Map.of("$select", "name", "$expand", "category")).body();
		assertTrue(expandedOnly.contains("\"category\":{"), expandedOnly);
		assertFalse(expandedOnly.contains("category@iot.navigationLink"),
				"expanded but not selected: no navigation link: " + expandedOnly);
		String selectedAndExpanded = get("/Product",
				Map.of("$select", "name,category", "$expand", "category")).body();
		assertTrue(selectedAndExpanded.contains("\"category@iot.navigationLink\":"
				+ "\"https://h.example/sta/v1.1/Product('p1')/category\""), selectedAndExpanded);

		String nested = get("/Product('p1')", Map.of("$select", "name",
				"$expand", "category($select=@iot.selfLink)")).body();
		assertTrue(nested.contains("\"category\":{\"@iot.selfLink\":"
				+ "\"https://h.example/sta/v1.1/Category('c1')\"}"), nested);
	}

	@Test
	@DisplayName("#125: a property value under the profile's member, OData keeps 'value'")
	void wireProfilePropertyMember() throws Exception {
		backendResult = dairyProducts();
		Response odata = get("/Product('p1')/name", Map.of());
		assertEquals(200, odata.status(), odata.body());
		assertTrue(odata.body().endsWith("\"value\":\"Milk\"}"), odata.body());

		speakProfile();
		assertEquals("{\"name\":\"Milk\"}", get("/Product('p1')/name", Map.of()).body());
		assertEquals("{\"tags\":[]}", get("/Product('p1')/tags", Map.of()).body(),
				"a collection value under the property name too");
		assertEquals("{\"reviews\":[]}", get("/Product('p1')/reviews", Map.of()).body());
		assertEquals("Milk", get("/Product('p1')/name/$value", Map.of()).body(), "$value is unchanged");
		assertTrue(get("/Product('p1')/category", Map.of()).body().startsWith("{\"@iot.id\":\"c1\""),
				"an entity is no property value");
	}

	@Test
	@DisplayName("#130: $value on a structured property — 400 in OData, its JSON for a profile that wants it")
	void structuredRawValue() throws Exception {
		List<EObject> products = dairyProducts();
		EObject milk = products.get(0);
		EClass reviewClass = EcoreHelper.getEClass(pkg, "Review");
		EObject review = pkg.getEFactoryInstance().create(reviewClass);
		review.eSet(reviewClass.getEStructuralFeature("stars"), 5);
		review.eSet(reviewClass.getEStructuralFeature("comment"), "fresh");
		@SuppressWarnings("unchecked")
		List<EObject> reviews = (List<EObject>) milk.eGet(productClass.getEStructuralFeature("reviews"));
		reviews.add(review);
		@SuppressWarnings("unchecked")
		List<String> tags = (List<String>) milk.eGet(productClass.getEStructuralFeature("tags"));
		tags.add("dairy");
		backendResult = products;

		assertEquals(400, get("/Product('p1')/reviews/$value", Map.of()).status(), "OData: primitive values only");

		speakProfile();
		Response complex = get("/Product('p1')/reviews/$value", Map.of());
		assertEquals(200, complex.status(), complex.body());
		assertTrue(complex.headers().getOrDefault("Content-Type", "").startsWith("application/json"),
				complex.headers().toString());
		assertEquals("[{\"stars\":5,\"comment\":\"fresh\"}]", complex.body());
		assertEquals("[\"dairy\"]", get("/Product('p1')/tags/$value", Map.of()).body());
		assertEquals("Milk", get("/Product('p1')/name/$value", Map.of()).body(), "a primitive stays text");
		assertEquals(400, get("/Product('p1')/category/$value", Map.of()).status(), "an entity has no $value");
	}

	@Test
	@DisplayName("#126: $ref on an entity set, paged and filtered like the set")
	void refOnEntitySet() throws Exception {
		backendResult = dairyProducts();
		Response refs = get("/Product/$ref", Map.of("$count", "true", "$top", "1"));
		assertEquals(200, refs.status(), refs.body());
		assertTrue(refs.body().contains("$metadata#Collection($ref)"), refs.body());
		assertTrue(refs.body().contains("\"@odata.count\":2"), refs.body());
		assertTrue(refs.body().contains("\"value\":[{\"@odata.id\":\"Product('p1')\"}]"), refs.body());
		assertTrue(refs.body().contains("\"@odata.nextLink\":"), refs.body());
		assertEquals(400, get("/Product/$ref", Map.of("$select", "name")).status());
		assertEquals(400, get("/Product/$ref", Map.of("$expand", "category")).status());
	}

	@Test
	@DisplayName("#126: references carry the profile's absolute self link")
	void wireProfileReferences() throws Exception {
		speakProfile();
		backendResult = dairyProducts();
		assertEquals("{\"value\":[{\"@iot.selfLink\":\"https://h.example/sta/v1.1/Product('p1')\"},"
				+ "{\"@iot.selfLink\":\"https://h.example/sta/v1.1/Product('p2')\"}]}",
				get("/Product/$ref", Map.of()).body());
		assertEquals("{\"@iot.selfLink\":\"https://h.example/sta/v1.1/Category('c1')\"}",
				get("/Product('p1')/category/$ref", Map.of()).body());
		String expanded = get("/Product('p1')", Map.of("$expand", "category/$ref")).body();
		assertTrue(expanded.contains("\"category\":{\"@iot.selfLink\":"
				+ "\"https://h.example/sta/v1.1/Category('c1')\"}"), expanded);
	}

	@Test
	@DisplayName("#121 D4: plain OData knows no selectable control information")
	void odataSelectsNoControls() throws Exception {
		backendResult = dairyProducts();
		assertEquals(400, get("/Product", Map.of("$select", "@iot.selfLink")).status());
	}

	@Test
	@DisplayName("#121 D1: plain OData is a profile too — nothing changes for a root without a target")
	void odataProfileIsPlainOData() throws Exception {
		backendResult = dairyProducts();
		String before = get("/Product", Map.of("$top", "1", "$expand", "category")).body();
		servlet.setWireProfile(new ODataWireProfile());
		servlet.activate(Map.of("odata.max.top", "50", "odata.max.expression.length", "128",
				"odata.max.nesting.depth", "8", "odata.max.body.size", "256"));
		String after = get("/Product", Map.of("$top", "1", "$expand", "category")).body();
		assertEquals(before, after);
		assertFalse(after.contains("http"), "links stay relative (#121 D8): " + after);
	}

	@Test
	@DisplayName("ADR-0010: root document and error body come from the profile")
	void wireProfileDocuments() throws Exception {
		speakProfile();
		Response root = get("/", Map.of());
		assertEquals(200, root.status(), root.body());
		assertTrue(root.body().contains("{\"name\":\"Product\",\"url\":\"https://h.example/sta/v1.1/Product\"}"),
				root.body());

		Response bad = get("/Product", Map.of("$filter", "nosuch eq 1"));
		assertEquals(400, bad.status());
		assertTrue(bad.body().startsWith("{\"code\":400,"), bad.body());
	}

	@Test
	@DisplayName("ADR-0010: the ETag is over the OData form, whatever the wire")
	void wireProfileKeepsTheETag() throws Exception {
		backendResult = dairyProducts();
		String odata = get("/Product('p1')", Map.of()).headers().get("ETag");
		speakProfile();
		assertEquals(odata, get("/Product('p1')", Map.of()).headers().get("ETag"));
	}

	@Test
	@DisplayName("$ref reads: entity references for single and collection navigations")
	void refReads() throws Exception {
		EClass categoryClass = EcoreHelper.getEClass(pkg, "Category");
		EObject dairy = pkg.getEFactoryInstance().create(categoryClass);
		dairy.eSet(categoryClass.getEStructuralFeature("id"), "c1");
		EObject cable = product("p2", "Cable", "1.50", null);
		EObject milk = product("p1", "Milk", "1.20", dairy);
		@SuppressWarnings("unchecked")
		List<EObject> accessories = (List<EObject>) milk
				.eGet(productClass.getEStructuralFeature("accessories"));
		accessories.add(cable);
		EObject review = pkg.getEFactoryInstance().create(EcoreHelper.getEClass(pkg, "Review"));
		@SuppressWarnings("unchecked")
		List<EObject> reviews = (List<EObject>) milk.eGet(productClass.getEStructuralFeature("reviews"));
		reviews.add(review);
		backendResult = List.of(milk, cable);

		Response single = get("/Product('p1')/category/$ref", Map.of());
		assertEquals(200, single.status(), single.body());
		assertTrue(single.body().contains("$metadata#$ref"), single.body());
		assertTrue(single.body().contains("\"@odata.id\":\"Category('c1')\""), single.body());

		Response collection = get("/Product('p1')/accessories/$ref", Map.of());
		assertEquals(200, collection.status(), collection.body());
		assertTrue(collection.body().contains("$metadata#Collection($ref)"), collection.body());
		assertTrue(collection.body().contains("\"@odata.id\":\"Product('p2')\""), collection.body());

		Response self = get("/Product('p1')/$ref", Map.of());
		assertEquals(200, self.status(), self.body());
		assertTrue(self.body().contains("\"@odata.id\":\"Product('p1')\""), self.body());

		assertEquals(501, get("/Product('p1')/reviews/$ref", Map.of()).status(),
				"keyless containment children have no canonical URL — honest 501");

		EObject lonely = product("p3", "Lonely", "1.00", null);
		backendResult = List.of(lonely);
		assertEquals(204, get("/Product('p3')/category/$ref", Map.of()).status(),
				"a null single navigation has no reference");
	}

	@Test
	@DisplayName("$expand=nav/$ref and cast-in-expand ([OData-URL] 5.1.3.1/5.1.3.2)")
	void expandRefsAndCasts() throws Exception {
		EClass discounted = EcoreHelper.getEClass(pkg, "DiscountedProduct");
		EObject sale = pkg.getEFactoryInstance().create(discounted);
		sale.eSet(discounted.getEStructuralFeature("id"), "d1");
		sale.eSet(discounted.getEStructuralFeature("name"), "SaleMilk");
		sale.eSet(discounted.getEStructuralFeature("discount"), 20);
		EObject bargain = pkg.getEFactoryInstance().create(discounted);
		bargain.eSet(discounted.getEStructuralFeature("id"), "d2");
		bargain.eSet(discounted.getEStructuralFeature("name"), "Bargain");
		bargain.eSet(discounted.getEStructuralFeature("discount"), 5);
		EObject cable = product("p2", "Cable", "1.50", null);
		EObject milk = product("p1", "Milk", "1.20", null);
		@SuppressWarnings("unchecked")
		List<EObject> accessories = (List<EObject>) milk
				.eGet(productClass.getEStructuralFeature("accessories"));
		accessories.addAll(List.of(cable, sale, bargain));
		backendResult = List.of(milk);

		Response refs = get("/Product", Map.of("$expand", "accessories/$ref"));
		assertEquals(200, refs.status(), refs.body());
		assertTrue(refs.body().contains("\"accessories\":[{\"@odata.id\":\"Product('p2')\"},"
				+ "{\"@odata.id\":\"DiscountedProduct('d1')\"},{\"@odata.id\":\"DiscountedProduct('d2')\"}"),
				"derived instances reference their most-derived set (each non-abstract type is one): "
						+ refs.body());
		assertFalse(refs.body().contains("\"Cable\""),
				"reference expansion carries ids only, no entity content: " + refs.body());

		Response cast = get("/Product", Map.of("$expand", "accessories/webshop.DiscountedProduct"));
		assertEquals(200, cast.status(), cast.body());
		assertTrue(cast.body().contains("\"SaleMilk\"") && cast.body().contains("\"Bargain\""),
				cast.body());
		assertFalse(cast.body().contains("\"Cable\""),
				"cast-in-expand keeps only derived instances: " + cast.body());

		Response filtered = get("/Product",
				Map.of("$expand", "accessories/webshop.DiscountedProduct($filter=discount gt 10)"));
		assertEquals(200, filtered.status(), filtered.body());
		assertTrue(filtered.body().contains("\"SaleMilk\""), filtered.body());
		assertFalse(filtered.body().contains("\"Bargain\""),
				"the nested filter runs against the derived type: " + filtered.body());

		assertEquals(400, get("/Product", Map.of("$expand", "accessories/webshop.NoSuch")).status(),
				"unknown cast type in $expand");
		assertEquals(501, get("/Product", Map.of("$expand", "accessories/$ref($filter=active eq true)"))
				.status(), "options on a /$ref expansion are not implemented");
		EObject review = pkg.getEFactoryInstance().create(EcoreHelper.getEClass(pkg, "Review"));
		@SuppressWarnings("unchecked")
		List<EObject> reviews = (List<EObject>) milk.eGet(productClass.getEStructuralFeature("reviews"));
		reviews.add(review);
		assertEquals(501, get("/Product", Map.of("$expand", "reviews/$ref")).status(),
				"keyless containment children have no entity references");
	}

	@Test
	@DisplayName("PATCH Set with a #$delta payload: upserts and @removed deletes")
	void collectionUpdate() throws Exception {
		String delta = """
				{"@context":"#$delta","value":[
				  {"id":"p1","name":"Milk Fresh"},
				  {"@id":"Product('p7')","name":"New Thing","price":"2.00"},
				  {"@removed":{"reason":"deleted"},"@id":"Product('p2')"}
				]}""";
		Response ok = callWrite("PATCH", "/Product", delta, "application/json");
		assertEquals(204, ok.status(), ok.body());
		assertEquals("'p2'", lastWriteKey.get(),
				"the removal was applied last — the raw key literal stays quoted (SPI contract)");

		assertEquals(400, callWrite("PATCH", "/Product",
				"{\"value\":[]}", "application/json").status(),
				"the #$delta context is mandatory");
		assertEquals(501, callWrite("PATCH", "/Product", """
				{"@context":"#$delta","value":[
				  {"@odata.context":"#Product/$link","source":"a","relationship":"r","target":"b"}
				]}""", "application/json").status(),
				"4.0 flattened link objects are honestly unimplemented");
		assertEquals(501, callWrite("PATCH", "/Product", """
				{"@context":"#$delta","value":[
				  {"id":"p1","accessories@delta":[]}
				]}""", "application/json").status(),
				"nested delta representations are honestly unimplemented");
		deleteFound = false;
		assertEquals(400, callWrite("PATCH", "/Product", """
				{"@context":"#$delta","value":[
				  {"@removed":{},"@id":"Product('nope')"}
				]}""", "application/json").status(),
				"removing an unknown entity fails the request");
		deleteFound = true;
		assertEquals(405, callWrite("PUT", "/Product", delta, "application/json").status(),
				"PUT stays entity-level only");
	}

	@Test
	@DisplayName("nested collection options in $expand and $select (Advanced 9.4–9.7 / 5.2–5.4)")
	void nestedCollectionOptions() throws Exception {
		EClass reviewClass = EcoreHelper.getEClass(pkg, "Review");
		EObject great = pkg.getEFactoryInstance().create(reviewClass);
		great.eSet(reviewClass.getEStructuralFeature("stars"), 5);
		great.eSet(reviewClass.getEStructuralFeature("comment"), "great");
		EObject good = pkg.getEFactoryInstance().create(reviewClass);
		good.eSet(reviewClass.getEStructuralFeature("stars"), 4);
		good.eSet(reviewClass.getEStructuralFeature("comment"), "good");
		EObject meh = pkg.getEFactoryInstance().create(reviewClass);
		meh.eSet(reviewClass.getEStructuralFeature("stars"), 2);
		meh.eSet(reviewClass.getEStructuralFeature("comment"), "meh");
		EObject milk = product("p1", "Milk", "1.20", null);
		@SuppressWarnings("unchecked")
		List<EObject> reviews = (List<EObject>) milk.eGet(productClass.getEStructuralFeature("reviews"));
		reviews.addAll(List.of(meh, great, good));
		backendResult = List.of(milk);

		Response expand = get("/Product",
				Map.of("$expand", "reviews($orderby=stars desc;$top=2;$count=true)"));
		assertEquals(200, expand.status(), expand.body());
		assertTrue(expand.body().contains("\"reviews@odata.count\":3"),
				"the inline count is the pre-paging total: " + expand.body());
		assertTrue(expand.body().indexOf("\"great\"") < expand.body().indexOf("\"good\""),
				"ordered by stars desc: " + expand.body());
		assertFalse(expand.body().contains("\"meh\""), "$top=2 drops the 2-star review");

		Response searched = get("/Product", Map.of("$expand", "reviews($search=great)"));
		assertEquals(200, searched.status(), searched.body());
		assertTrue(searched.body().contains("\"great\"") && !searched.body().contains("\"good\""),
				"$search matches the item type's string properties: " + searched.body());

		Response select = get("/Product",
				Map.of("$select", "name,reviews($orderby=stars asc;$top=1)"));
		assertEquals(200, select.status(), select.body());
		assertTrue(select.body().contains("\"meh\"") && !select.body().contains("\"great\""),
				"selected collections order and page too: " + select.body());

		Response selectCount = get("/Product", Map.of("$select", "name,reviews($count=true)"));
		assertEquals(200, selectCount.status(), selectCount.body());
		assertTrue(selectCount.body().contains("\"reviews@odata.count\":3"), selectCount.body());

		Response skipped = get("/Product", Map.of("$expand", "reviews($orderby=stars desc;$skip=2)"));
		assertTrue(skipped.body().contains("\"meh\"") && !skipped.body().contains("\"great\""),
				"$skip drops the leading items: " + skipped.body());

		assertEquals(400, get("/Product", Map.of("$select", "tags($search=x)")).status(),
				"$search over a primitive collection has no property to match");
		assertEquals(400, get("/Product", Map.of("$expand", "reviews($top=nope)")).status(),
				"malformed nested $top");
	}

	@Test
	@DisplayName("$expand=nav($levels=N) expands self-recursive navigations N deep (9.8)")
	void expandLevels() throws Exception {
		EObject l3 = product("p3", "Level3", "3.00", null);
		EObject l2 = product("p2", "Level2", "2.00", null);
		EObject l1 = product("p1", "Level1", "1.00", null);
		@SuppressWarnings("unchecked")
		List<EObject> a1 = (List<EObject>) l1.eGet(productClass.getEStructuralFeature("accessories"));
		a1.add(l2);
		@SuppressWarnings("unchecked")
		List<EObject> a2 = (List<EObject>) l2.eGet(productClass.getEStructuralFeature("accessories"));
		a2.add(l3);
		backendResult = List.of(l1);

		Response one = get("/Product('p1')", Map.of("$expand", "accessories"));
		assertTrue(one.body().contains("\"Level2\"") && !one.body().contains("\"Level3\""),
				"a plain expand stays one level deep: " + one.body());

		Response two = get("/Product('p1')", Map.of("$expand", "accessories($levels=2)"));
		assertEquals(200, two.status(), two.body());
		assertTrue(two.body().contains("\"Level2\"") && two.body().contains("\"Level3\""),
				"$levels=2 expands the chain two levels deep: " + two.body());

		Response max = get("/Product('p1')", Map.of("$expand", "accessories($levels=max)"));
		assertEquals(200, max.status(), max.body());
		assertTrue(max.body().contains("\"Level3\""), max.body());

		assertEquals(400, get("/Product('p1')",
				Map.of("$expand", "accessories($levels=0)")).status(), "levels below 1");
		assertEquals(400, get("/Product('p1')",
				Map.of("$expand", "accessories($levels=99)")).status(), "levels above the cap");
	}

	@Test
	@DisplayName("nested @parameter aliases resolve inside $expand/$select options (13.2.3/9)")
	void nestedParameterAliases() throws Exception {
		EClass reviewClass = EcoreHelper.getEClass(pkg, "Review");
		EObject great = pkg.getEFactoryInstance().create(reviewClass);
		great.eSet(reviewClass.getEStructuralFeature("stars"), 5);
		great.eSet(reviewClass.getEStructuralFeature("comment"), "great");
		EObject meh = pkg.getEFactoryInstance().create(reviewClass);
		meh.eSet(reviewClass.getEStructuralFeature("stars"), 2);
		meh.eSet(reviewClass.getEStructuralFeature("comment"), "meh");
		EObject milk = product("p1", "Milk", "1.20", null);
		@SuppressWarnings("unchecked")
		List<EObject> reviews = (List<EObject>) milk.eGet(productClass.getEStructuralFeature("reviews"));
		reviews.addAll(List.of(great, meh));
		backendResult = List.of(milk);

		Response expanded = get("/Product",
				Map.of("$expand", "reviews($filter=stars ge @min)", "@min", "4"));
		assertEquals(200, expanded.status(), expanded.body());
		assertTrue(expanded.body().contains("\"great\"") && !expanded.body().contains("\"meh\""),
				"the alias value reaches the nested filter: " + expanded.body());

		Response selected = get("/Product",
				Map.of("$select", "name,reviews($filter=stars ge @min)", "@min", "4"));
		assertEquals(200, selected.status(), selected.body());
		assertTrue(selected.body().contains("\"great\"") && !selected.body().contains("\"meh\""),
				selected.body());

		assertEquals(400, get("/Product",
				Map.of("$expand", "reviews($filter=stars ge @missing)")).status(),
				"an unresolved alias fails the parse");
	}

	@Test
	@DisplayName("4.01 URL variants (13.2.1/9.3+9.5): parenless and unqualified operation calls")
	void operationUrlVariants() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		servlet.addOperationHandler(new ODataOperationHandler() {
			@Override
			public boolean handles(String qualifiedOperationName) {
				return qualifiedOperationName.endsWith(".featured")
						|| qualifiedOperationName.endsWith(".summary")
						|| qualifiedOperationName.endsWith(".label");
			}

			@Override
			public Object invoke(org.eclipse.emf.ecore.EOperation operation, EObject boundInstance,
					Map<String, Object> parameters) {
				return switch (operation.getName()) {
					case "featured" -> product("p9", "Featured", "9.99", null);
					case "summary" -> "a summary";
					default -> parameters.getOrDefault("prefix", "?") + ":labelled";
				};
			}
		});

		// 9.3: parameterless function import WITHOUT parentheses
		Response parenless = get("/featured", Map.of());
		assertEquals(200, parenless.status(), parenless.body());
		assertTrue(parenless.body().contains("\"Featured\""), parenless.body());

		// 9.3: parameterless BOUND function without parentheses — qualified and unqualified
		Response qualified = get("/Product('p1')/webshop.summary", Map.of());
		assertEquals(200, qualified.status(), qualified.body());
		assertTrue(qualified.body().contains("a summary"), qualified.body());
		Response unqualifiedParenless = get("/Product('p1')/summary", Map.of());
		assertEquals(200, unqualifiedParenless.status(), unqualifiedParenless.body());

		// 9.5: unqualified (default-namespace) bound function WITH parameters
		Response unqualified = get("/Product('p1')/label(prefix='X')", Map.of());
		assertEquals(200, unqualified.status(), unqualified.body());
		assertTrue(unqualified.body().contains("X:labelled"), unqualified.body());

		// 9.5: unqualified bound action (POST, parameters in the body)
		Response action = callWrite("POST", "/Product('p1')/label",
				"{\"prefix\":\"Y\"}", "application/json");
		assertEquals(200, action.status(), action.body());
		assertTrue(action.body().contains("Y:labelled"), action.body());

		// 9.4: an action import invoked WITHOUT a body (empty parameter set)
		servlet.addOperationHandler(new ODataOperationHandler() {
			@Override
			public boolean handles(String qualifiedOperationName) {
				return qualifiedOperationName.endsWith(".touch");
			}

			@Override
			public Object invoke(org.eclipse.emf.ecore.EOperation operation, EObject boundInstance,
					Map<String, Object> parameters) {
				return null; // void action
			}
		});
		assertEquals(204, callWrite("POST", "/touch", "", "application/json").status(),
				"an empty body is a legal parameterless invocation");

		// properties still win the name lookup — an unknown bare segment stays a 404
		assertEquals(404, get("/Product('p1')/nosuch", Map.of()).status());
	}

	@Test
	@DisplayName("Prefer: respond-async parks the result behind a one-shot status monitor (11.6)")
	void asyncResponses() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response accepted = call("GET", "/Product", Map.of(), null, null,
				Map.of("Prefer", "respond-async"));
		assertEquals(202, accepted.status(), accepted.body());
		assertEquals("respond-async", accepted.headers().get("Preference-Applied"));
		String monitor = accepted.headers().get("Location");
		assertNotNull(monitor);
		assertTrue(monitor.contains("/$async/"), monitor);

		String monitorPath = monitor.substring("/odata".length());
		Response result = awaitMonitor(monitorPath);
		assertEquals(200, result.status(), result.body());
		assertTrue(result.headers().get("Content-Type").startsWith("application/http"),
				"the parked response travels as an application/http message");
		assertTrue(result.body().startsWith("HTTP/1.1 200 OK"), result.body());
		assertTrue(result.body().contains("\"Milk\""), result.body());

		assertEquals(404, get(monitorPath, Map.of()).status(),
				"the monitor is one-shot — gone once retrieved");

		// DELETE cancels an unretrieved result
		Response accepted2 = call("GET", "/Product", Map.of(), null, null,
				Map.of("Prefer", "respond-async"));
		String monitorPath2 = accepted2.headers().get("Location").substring("/odata".length());
		assertEquals(204, callWrite("DELETE", monitorPath2, "", "application/json").status());
		assertEquals(404, get(monitorPath2, Map.of()).status());
	}

	@Test
	@DisplayName("respond-async runs in the background: monitor answers 202 while the execution "
			+ "is still working, DELETE aborts it (11.6)")
	void asyncExecutionInBackground() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		CountDownLatch gate = new CountDownLatch(1);
		backendGate.set(gate);
		try {
			Response accepted = call("GET", "/Product", Map.of(), null, null,
					Map.of("Prefer", "respond-async"));
			assertEquals(202, accepted.status(), accepted.body());
			String monitorPath = accepted.headers().get("Location").substring("/odata".length());

			Response pending = get(monitorPath, Map.of());
			assertEquals(202, pending.status(),
					"the accepting thread returned before the backend — the monitor must report "
							+ "a still-running execution");
			assertTrue(pending.headers().get("Location").contains("/$async/"),
					"a pending monitor re-announces itself via Location");
			assertEquals(202, get(monitorPath, Map.of()).status(),
					"polling a pending monitor does not consume it");

			gate.countDown();
			Response result = awaitMonitor(monitorPath);
			assertEquals(200, result.status(), result.body());
			assertTrue(result.body().contains("\"Milk\""), result.body());

			// second async run: DELETE while the worker hangs in the backend aborts it
			gate = new CountDownLatch(1);
			backendGate.set(gate);
			Response accepted2 = call("GET", "/Product", Map.of(), null, null,
					Map.of("Prefer", "respond-async"));
			String monitorPath2 = accepted2.headers().get("Location").substring("/odata".length());
			assertEquals(202, get(monitorPath2, Map.of()).status());
			assertEquals(204, callWrite("DELETE", monitorPath2, "", "application/json").status());
			assertEquals(404, get(monitorPath2, Map.of()).status(),
					"a cancelled monitor is gone");
		} finally {
			backendGate.set(null);
			gate.countDown(); // never leave a worker parked on the gate
		}
	}

	@Test
	@DisplayName("respond-async: the in-flight cap refuses excess concurrent executions with 503")
	void asyncInflightCapReturns503() throws Exception {
		servlet.activate(Map.of("odata.max.async.inflight", "1"));
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		CountDownLatch gate = new CountDownLatch(1);
		backendGate.set(gate);
		try {
			// the first async request takes the single permit; its execution blocks on the gate
			Response first = call("GET", "/Product", Map.of(), null, null,
					Map.of("Prefer", "respond-async"));
			assertEquals(202, first.status(), first.body());
			// the second finds no permit → refused with 503 + Retry-After (not accepted-and-queued)
			Response second = call("GET", "/Product", Map.of(), null, null,
					Map.of("Prefer", "respond-async"));
			assertEquals(503, second.status(), second.body());
			assertEquals("1", second.headers().get("Retry-After"), second.body());

			// release the first execution, drain it → the permit frees
			gate.countDown();
			awaitMonitor(first.headers().get("Location").substring("/odata".length()));

			backendGate.set(null);
			Response third = call("GET", "/Product", Map.of(), null, null,
					Map.of("Prefer", "respond-async"));
			assertEquals(202, third.status(), "a fresh async request is accepted again: " + third.body());
		} finally {
			backendGate.set(null);
			gate.countDown();
		}
	}

	@Test
	@DisplayName("respond-async: a non-positive in-flight cap disables the guard (documented foot-gun)")
	void asyncInflightCapDisabled() throws Exception {
		servlet.activate(Map.of("odata.max.async.inflight", "0"));
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		// with the guard off, several concurrent async requests are all accepted
		for (int i = 0; i < 5; i++) {
			assertEquals(202, call("GET", "/Product", Map.of(), null, null,
					Map.of("Prefer", "respond-async")).status());
		}
	}

	/** Polls a status monitor until the background execution delivered (or fails the test). */
	private Response awaitMonitor(String monitorPath) throws Exception {
		for (int attempt = 0; attempt < 500; attempt++) {
			Response response = get(monitorPath, Map.of());
			if (response.status() != 202) {
				return response;
			}
			Thread.sleep(10);
		}
		throw new AssertionError("async execution never completed: " + monitorPath);
	}

	@Test
	@DisplayName("destructive: path traversal shapes are plain 404s")
	void pathShapes() throws Exception {
		assertEquals(404, get("/Product/../secret", Map.of()).status());
		assertEquals(404, get("/a/b/c", Map.of()).status());
	}

	// --- change tracking ([OData-Protocol] 11.3) ---

	private DeltaService.DeltaResult deltaResult =
			new DeltaService.DeltaResult(List.of(), List.of(), "0");
	private final AtomicReference<String> lastDeltaToken = new AtomicReference<>();
	private final AtomicReference<EntityQuery> lastDeltaQuery = new AtomicReference<>();
	private boolean deltaGone = false;
	private boolean deltaExpandCapable = false;

	private void registerDeltaService() {
		servlet.addDeltaService(new DeltaService() {
			@Override
			public boolean supports(EClass entityType) {
				return entityType == productClass;
			}

			@Override
			public boolean supportsExpandTracking() {
				return deltaExpandCapable;
			}

			@Override
			public String trackingToken(EClass entityType) {
				return "42";
			}

			@Override
			public DeltaResult changesSince(EntityQuery query, String token) {
				lastDeltaQuery.set(query);
				lastDeltaToken.set(token);
				if (deltaGone) {
					throw new DeltaGoneException("gone");
				}
				return deltaResult;
			}
		});
	}

	@Test
	@DisplayName("Prefer: odata.track-changes → delta link on the last page, preference applied")
	void trackChangesPreference() throws Exception {
		registerDeltaService();
		backendResult = List.of(product("p1", "Milk", "1.20", null));

		Response tracked = call("GET", "/Product", Map.of("$filter", "price gt 1.00"), null, null,
				Map.of("Prefer", "odata.track-changes"));
		assertEquals(200, tracked.status());
		assertTrue(tracked.body().contains("\"@odata.deltaLink\":\"/odata/Product?"), tracked.body());
		assertTrue(tracked.body().contains("$deltatoken=42"), tracked.body());
		assertTrue(tracked.body().contains("$filter=price+gt+1.00"),
				"the delta link re-encodes the defining query: " + tracked.body());
		assertEquals("odata.track-changes", tracked.headers().get("Preference-Applied"));

		Response untracked = get("/Product", Map.of());
		assertFalse(untracked.body().contains("deltaLink"), "no preference, no delta link");

		Response expanded = call("GET", "/Product", Map.of("$expand", "category"), null, null,
				Map.of("Prefer", "odata.track-changes"));
		assertEquals(200, expanded.status());
		assertFalse(expanded.body().contains("deltaLink"),
				"change tracking with $expand is outside the supported shape — preference not applied");
		assertFalse("odata.track-changes".equals(expanded.headers().get("Preference-Applied")));
	}

	@Test
	@DisplayName("without a delta backend the preference is ignored and a token answers 501")
	void trackChangesWithoutBackend() throws Exception {
		backendResult = List.of(product("p1", "Milk", "1.20", null));
		Response tracked = call("GET", "/Product", Map.of(), null, null,
				Map.of("Prefer", "odata.track-changes"));
		assertEquals(200, tracked.status());
		assertFalse(tracked.body().contains("deltaLink"));
		assertFalse("odata.track-changes".equals(tracked.headers().get("Preference-Applied")));

		assertEquals(501, get("/Product", Map.of("$deltatoken", "42")).status());
	}

	@Test
	@DisplayName("following a delta link: upserts, 4.01 @removed entries, fresh delta link")
	void deltaResponse() throws Exception {
		registerDeltaService();
		deltaResult = new DeltaService.DeltaResult(
				List.of(product("p1", "Milk", "1.20", null)),
				List.of(new DeltaService.Removal(Map.of("id", "p9"), DeltaService.REASON_DELETED)),
				"77");

		Response delta = get("/Product", Map.of("$deltatoken", "42", "$filter", "price gt 1.00"));
		assertEquals(200, delta.status(), delta.body());
		assertTrue(delta.body().contains("$metadata#Product/$delta\""), delta.body());
		assertTrue(delta.body().contains("\"Milk\""), "changed entities carry their current state");
		assertTrue(delta.body().contains("\"@removed\":{\"reason\":\"deleted\"}"), delta.body());
		assertTrue(delta.body().contains("\"@id\":\"Product('p9')\""), delta.body());
		assertTrue(delta.body().contains("\"@odata.deltaLink\":\"/odata/Product?"), delta.body());
		assertTrue(delta.body().contains("$deltatoken=77"),
				"the follow-up link carries the NEXT token: " + delta.body());
		assertEquals("42", lastDeltaToken.get());
		assertNotNull(lastDeltaQuery.get().filter(), "the defining filter is re-parsed and passed");
	}

	@Test
	@DisplayName("a 4.0 client receives the $deletedEntity form")
	void deltaResponse40() throws Exception {
		registerDeltaService();
		deltaResult = new DeltaService.DeltaResult(List.of(),
				List.of(new DeltaService.Removal(Map.of("id", "p9"), DeltaService.REASON_CHANGED)),
				"77");

		Response delta = call("GET", "/Product", Map.of("$deltatoken", "42"), null, "4.0");
		assertEquals(200, delta.status(), delta.body());
		assertTrue(delta.body().contains("\"@odata.context\":\"#Product/$deletedEntity\""), delta.body());
		assertTrue(delta.body().contains("\"reason\":\"changed\""), delta.body());
		assertTrue(delta.body().contains("\"id\":\"Product('p9')\""), delta.body());
		assertFalse(delta.body().contains("@removed"), "4.0 payloads use the context-fragment form");
	}

	@Test
	@DisplayName("expanded change tracking (4.01): full expanded representations in the delta")
	void deltaWithExpand() throws Exception {
		registerDeltaService();
		deltaExpandCapable = true;
		EObject cable = product("p2", "Cable", "1.50", null);
		EObject milk = product("p1", "Milk", "1.20", null);
		@SuppressWarnings("unchecked")
		List<EObject> accessories = (List<EObject>) milk
				.eGet(productClass.getEStructuralFeature("accessories"));
		accessories.add(cable);
		backendResult = List.of(milk);
		deltaResult = new DeltaService.DeltaResult(List.of(milk), List.of(), "77");

		Response tracked = call("GET", "/Product", Map.of("$expand", "accessories"), null, null,
				Map.of("Prefer", "odata.track-changes"));
		assertEquals(200, tracked.status(), tracked.body());
		assertTrue(tracked.body().contains("\"@odata.deltaLink\""),
				"an expand-capable backend applies the preference for 4.01 clients: " + tracked.body());
		assertTrue(tracked.body().contains("$expand=accessories"),
				"the delta link re-encodes the defining $expand: " + tracked.body());

		Response delta = get("/Product", Map.of("$deltatoken", "42", "$expand", "accessories"));
		assertEquals(200, delta.status(), delta.body());
		assertTrue(delta.body().contains("\"Cable\""),
				"upserts carry the FULL expanded representation: " + delta.body());
		assertNotNull(lastDeltaQuery.get());
		assertEquals(List.of("accessories"), lastDeltaQuery.get().expandPaths(),
				"the defining query hands the expanded navigations to the backend");

		Response old = call("GET", "/Product",
				Map.of("$deltatoken", "42", "$expand", "accessories"), null, "4.0");
		assertEquals(501, old.status(),
				"4.0 clients need the flattened form we do not emit: " + old.body());

		deltaExpandCapable = false;
		Response incapable = call("GET", "/Product", Map.of("$expand", "accessories"), null, null,
				Map.of("Prefer", "odata.track-changes"));
		assertEquals(200, incapable.status());
		assertFalse(incapable.body().contains("deltaLink"),
				"without expand-capable tracking the preference stays unapplied");
	}

	@Test
	@DisplayName("delta paging and /$count on a delta link")
	void deltaPagingAndCount() throws Exception {
		registerDeltaService();
		deltaResult = new DeltaService.DeltaResult(
				List.of(product("p1", "Milk", "1.20", null)),
				List.of(new DeltaService.Removal(Map.of("id", "p9"), DeltaService.REASON_DELETED)),
				"77", true);

		Response paged = call("GET", "/Product", Map.of("$deltatoken", "42"), null, null,
				Map.of("Prefer", "odata.maxpagesize=1"));
		assertEquals(200, paged.status(), paged.body());
		assertTrue(paged.body().contains("\"@odata.nextLink\""),
				"a truncated window continues with a NEXT link: " + paged.body());
		assertFalse(paged.body().contains("@odata.deltaLink"),
				"the delta link only appears on the final page");
		assertTrue(paged.body().contains("$deltatoken=77"),
				"the next link carries the page-boundary token: " + paged.body());

		Response count = get("/Product/$count", Map.of("$deltatoken", "42"));
		assertEquals(200, count.status(), count.body());
		assertEquals("2", count.body(), "added/changed + deleted entities count (11.3.2)");
	}

	@Test
	@DisplayName("an aged-out token answers 410 Gone with the refetch URL")
	void deltaGone() throws Exception {
		registerDeltaService();
		deltaGone = true;
		Response gone = get("/Product", Map.of("$deltatoken", "1", "$filter", "price gt 1.00"));
		assertEquals(410, gone.status());
		String location = gone.headers().get("Location");
		assertNotNull(location, "Location carries the defining query for the refetch");
		assertFalse(location.contains("$deltatoken"), location);
		assertTrue(location.contains("filter="), location);
	}

	@Test
	@DisplayName("destructive: delta tokens only combine with the defining-query options and only on sets")
	void deltaGuards() throws Exception {
		registerDeltaService();
		assertEquals(400, get("/Product", Map.of("$deltatoken", "42", "$top", "3")).status(),
				"clients MUST NOT append options to a delta link");
		assertEquals(400, get("/Product('p1')", Map.of("$deltatoken", "42")).status(),
				"a delta link addresses a SET");
	}

	@Test
	@DisplayName("$metadata advertises Capabilities.ChangeTracking")
	void metadataChangeTracking() throws Exception {
		registerDeltaService();
		Response metadata = get("/$metadata", Map.of());
		assertTrue(metadata.body().contains("Org.OData.Capabilities.V1.ChangeTracking"),
				metadata.body());
		assertTrue(metadata.body().contains("\"Supported\"")
				|| metadata.body().contains("Property=\"Supported\""), metadata.body());
	}

	// --- #103: Aggregation.ApplySupported from what the backends report ---

	@Test
	@DisplayName("$metadata: no ApplySupported and no Aggregation reference while no backend reports $apply")
	void metadataWithoutApplySupport() throws Exception {
		Response xml = get("/$metadata", Map.of());
		assertFalse(xml.body().contains("Org.OData.Aggregation.V1"), xml.body());
	}

	@Test
	@DisplayName("$metadata: sets whose backends differ carry their own ApplySupported, in XML and JSON")
	void metadataApplySupportedPerSet() throws Exception {
		fixtureApplySupport = new ApplySupport(List.of("aggregate", "groupby"), Rollup.NONE);

		String xml = get("/$metadata", Map.of()).body();
		assertTrue(xml.contains("Org.OData.Aggregation.V1.xml")
				&& xml.contains("Namespace=\"Org.OData.Aggregation.V1\""), "vocabulary reference: " + xml);
		String productSet = element(xml, "<edm:EntitySet EntityType=\"webshop.Product\" Name=\"Product\"", "</edm:EntitySet>");
		assertTrue(productSet.contains("Term=\"Org.OData.Aggregation.V1.ApplySupported\""), productSet);
		assertTrue(productSet.contains("<edm:String>aggregate</edm:String>")
				&& productSet.contains("<edm:String>groupby</edm:String>")
				&& !productSet.contains("<edm:String>concat</edm:String>"), productSet);
		assertTrue(productSet.contains("Org.OData.Aggregation.V1.RollupType/None"), productSet);
		String container = xml.substring(xml.indexOf("<edm:EntityContainer"));
		assertEquals(1, container.split("Aggregation.V1.ApplySupported", -1).length - 1,
				"only the Product set: the other sets have no backend for $apply: " + container);

		String json = get("/$metadata", Map.of("$format", "json")).body().replaceAll("\\s", "");
		assertTrue(json.contains("\"@Org.OData.Aggregation.V1.ApplySupported\":{"), json);
		assertTrue(json.contains("\"Transformations\":[\"aggregate\",\"groupby\"]"), json);
		assertTrue(json.contains("Org.OData.Aggregation.V1.RollupType/None"), json);
	}

	@Test
	@DisplayName("$metadata: one ApplySupported on the container when every set's backend agrees")
	void metadataApplySupportedOnContainer() throws Exception {
		ApplySupport support = new ApplySupport(List.of("aggregate", "groupby", "concat"),
				Rollup.MULTIPLE_HIERARCHIES);
		fixtureApplySupport = support;
		QueryService others = new QueryService() {
			@Override
			public boolean supports(EClass entityType) {
				return entityType != productClass;
			}

			@Override
			public QueryResult execute(EntityQuery query) {
				return new QueryResult(List.of(), -1);
			}

			@Override
			public ApplySupport applySupport() {
				return support;
			}
		};
		servlet.bindQueryService(others, Map.of());
		try {
			String xml = get("/$metadata", Map.of()).body();
			String container = element(xml, "<edm:EntityContainer", "</edm:EntityContainer>");
			assertEquals(1, container.split("Aggregation.V1.ApplySupported", -1).length - 1, container);
			String head = container.substring(0, container.indexOf("<edm:EntitySet"));
			String tail = container.substring(container.lastIndexOf("</edm:EntitySet>"));
			assertTrue((head + tail).contains("Aggregation.V1.ApplySupported"),
					"the annotation sits on the container, not on a set: " + container);
			assertTrue(container.contains("Org.OData.Aggregation.V1.RollupType/MultipleHierarchies"),
					container);
		} finally {
			servlet.unbindQueryService(others);
		}
	}

	private static String element(String xml, String start, String end) {
		int from = xml.indexOf(start);
		assertTrue(from >= 0, start + " in " + xml);
		return xml.substring(from, xml.indexOf(end, from) + end.length());
	}

	private static Path findResource(String... candidatesRelative) {
		Path start = Path.of("").toAbsolutePath();
		for (Path dir = start; dir != null; dir = dir.getParent()) {
			for (String rel : candidatesRelative) {
				Path p = dir.resolve(rel);
				if (Files.exists(p)) {
					return p;
				}
			}
		}
		throw new IllegalStateException("test resource not found from " + start);
	}

	// --- #119: wire properties over model attributes, meaning from the profile's handler ---

	/** A neutral handler: {@code label} = {@code "name#rating"}, compared and sorted by its parts. */
	private final class LabelHandler implements WirePropertyHandler {
		private final EAttribute name = (EAttribute) productClass.getEStructuralFeature("name");
		private final EAttribute rating = (EAttribute) productClass.getEStructuralFeature("rating");

		@Override
		public Object write(EObject entity) {
			return entity.eGet(name) == null ? null : entity.eGet(name) + "#" + entity.eGet(rating);
		}

		@Override
		public Map<EAttribute, Object> read(Object value) {
			if (value == null) {
				Map<EAttribute, Object> cleared = new HashMap<>();
				cleared.put(name, null);
				return cleared;
			}
			if (!(value instanceof String text) || !text.contains("#")) {
				throw new IllegalArgumentException("a label is 'name#rating'");
			}
			String[] parts = text.split("#");
			return Map.of(name, parts[0], rating, Integer.valueOf(parts[1]));
		}

		@Override
		public WireCondition compare(WireOperator operator, OperandKind operand) {
			return switch (operand) {
			case STRING -> WireCondition.compare(name, operator);
			case NULL -> operator == WireOperator.EQ ? WireCondition.isNull(name)
					: WireCondition.not(WireCondition.isNull(name));
			default -> throw new IllegalArgumentException("a label compares with text");
			};
		}

		@Override
		public EAttribute operandOf(String function) {
			return "length".equals(function) ? name : null;
		}

		@Override
		public List<EAttribute> orderBy() {
			return List.of(rating, name);
		}
	}

	/** {@link TestProfile} plus the wire property {@code label} on Product. */
	private final class LabelProfile implements WireProfile {
		private final WireProperty label = WireMappingFactory.eINSTANCE.createWireProperty();
		private final List<EAttribute> parts;

		LabelProfile(EAttribute... parts) {
			this.parts = List.of(parts);
			label.setName("label");
			label.getParts().addAll(this.parts);
		}

		@Override
		public ControlNames controls() {
			return testProfile.controls();
		}

		@Override
		public boolean keyInBody(EClass type) {
			return false;
		}

		@Override
		public String propertyMember(EStructuralFeature property) {
			return property.getName();
		}

		@Override
		public Optional<WireMapping> mapping() {
			ClassMapping product = WireMappingFactory.eINSTANCE.createClassMapping();
			product.setEClass(productClass);
			product.getProperties().add(label);
			WireMapping mapping = WireMappingFactory.eINSTANCE.createWireMapping();
			mapping.getClasses().add(product);
			return Optional.of(mapping);
		}

		@Override
		public Optional<WirePropertyHandler> handler(WireProperty property) {
			return Optional.of(new LabelHandler());
		}
	}

	private void speakLabel() {
		servlet.setWireProfile(new LabelProfile((EAttribute) productClass.getEStructuralFeature("name"),
				(EAttribute) productClass.getEStructuralFeature("rating")));
		servlet.activate(Map.of("odata.max.top", "50", "odata.max.expression.length", "128",
				"odata.max.nesting.depth", "8", "odata.max.body.size", "256"));
	}

	@Test
	@DisplayName("#119: the wire property replaces its parts in the payload and under $select")
	void wirePropertyPayload() throws Exception {
		speakLabel();
		backendResult = dairyProducts();

		String all = get("/Product", Map.of()).body();
		assertTrue(all.contains("{\"@iot.id\":\"p1\",\"@iot.selfLink\":\"Product('p1')\",\"label\":\"Milk#0\",\"price\":1.20"), all);
		assertFalse(all.contains("\"name\""), "the parts are not on the wire: " + all);
		assertFalse(all.contains("\"rating\""), all);

		assertTrue(get("/Product", Map.of("$select", "label")).body().contains("\"value\":[{\"label\":\"Milk#0\"}"));
		assertTrue(get("/Product", Map.of("$select", "@iot.id")).body().contains("\"value\":[{\"@iot.id\":\"p1\"}"),
				"the key value name selects the key (E9)");
		assertEquals(400, get("/Product", Map.of("$select", "name")).status(), "a part is not addressable");
	}

	@Test
	@DisplayName("#119: $filter and $orderby reach the backend as conditions over the parts")
	void wirePropertyQuery() throws Exception {
		speakLabel();
		backendResult = dairyProducts();

		assertEquals(200, get("/Product", Map.of("$filter", "label eq 'Milk'")).status());
		OperationCallExp eq = (OperationCallExp) lastQuery.get().filter();
		assertEquals("=", eq.getName());
		assertEquals("name", ((PropertyCallExp) eq.getOwnedSource())
				.getReferredProperty().getName());

		assertEquals(200, get("/Product", Map.of("$filter", "@iot.id eq 'p1'")).status());
		assertEquals("id", ((PropertyCallExp)
				((OperationCallExp) lastQuery.get().filter()).getOwnedSource()).getReferredProperty().getName());

		assertEquals(200, get("/Product", Map.of("$orderby", "label desc")).status());
		assertEquals(List.of("rating", "name"), lastQuery.get().orderBy().stream()
				.map(segment -> ((PropertyCallExp) segment.expression())
						.getReferredProperty().getName()).toList());
		assertFalse(lastQuery.get().orderBy().get(0).ascending());

		Response handlerSays400 = get("/Product", Map.of("$filter", "label eq 4"));
		assertEquals(400, handlerSays400.status());
		assertTrue(handlerSays400.body().contains("a label compares with text"), handlerSays400.body());
		assertEquals(400, get("/Product", Map.of("$filter", "rating gt 1")).status(), "a part is not addressable");
		assertEquals(501, get("/Product", Map.of("$filter", "label eq label")).status());
	}

	@Test
	@DisplayName("#119: a property request on a wire property, also as $value")
	void wirePropertyRequest() throws Exception {
		speakLabel();
		backendResult = dairyProducts();

		assertEquals("{\"label\":\"Milk#0\"}", get("/Product('p1')/label", Map.of()).body());
		assertEquals("Milk#0", get("/Product('p1')/label/$value", Map.of()).body());
		assertEquals(404, get("/Product('p1')/name", Map.of()).status(), "a part is not addressable");
	}

	@Test
	@DisplayName("#119: writes read the wire property through the handler")
	void wirePropertyWrite() throws Exception {
		speakLabel();
		backendResult = dairyProducts().subList(0, 1);

		Response created = callWrite("POST", "/Product", "{\"id\":\"p9\",\"label\":\"Cheese#3\"}", "application/json");
		assertEquals(201, created.status(), created.body());
		assertEquals("Cheese", lastWritePayload.get().eGet(productClass.getEStructuralFeature("name")));
		assertEquals(3, lastWritePayload.get().eGet(productClass.getEStructuralFeature("rating")));

		Response invalid = callWrite("POST", "/Product", "{\"id\":\"p9\",\"label\":5}", "application/json");
		assertEquals(400, invalid.status());
		assertTrue(invalid.body().contains("a label is 'name#rating'"), invalid.body());
		assertEquals(400, callWrite("POST", "/Product", "{\"id\":\"p9\",\"name\":\"x\"}", "application/json").status(),
				"a part is not addressable");

		Response cleared = callWrite("PATCH", "/Product('p1')", Map.of(), "{\"label\":null}",
				"application/json", Map.of("If-Match", "*"));
		assertEquals(2, cleared.status() / 100, cleared.body());
		assertTrue(lastReplace.get(), "clearing a part is a replace of the current state");
		assertNull(lastWritePayload.get().eGet(productClass.getEStructuralFeature("name")));
		assertEquals(new BigDecimal("1.20"), lastWritePayload.get().eGet(productClass.getEStructuralFeature("price")),
				"the rest of the current state stays");

		assertEquals(204, callWrite("PUT", "/Product('p1')/label", Map.of(), "{\"label\":\"Quark#2\"}",
				"application/json", Map.of("If-Match", "*")).status());
		assertEquals("Quark", lastWritePayload.get().eGet(productClass.getEStructuralFeature("name")));
	}

	@Test
	@DisplayName("#119: a mapping the runtime cannot serve fails the root")
	void wireMappingBroken() {
		EClass category = EcoreHelper.getEClass(pkg, "Category");
		servlet.setWireProfile(new LabelProfile((EAttribute) category.getEStructuralFeature("name")));
		assertTrue(assertThrows(IllegalArgumentException.class, () -> servlet.activate(Map.of()))
				.getMessage().contains("no attribute of Product"));
	}

	// --- #117 / #118 / #120: the read side, JSON values, partial collections ---

	@Test
	@DisplayName("#117: the key value member is the key — a nested one links, a nested entity without key is created")
	void deepInsertWithKeyValues() throws Exception {
		speakProfile();
		writeTypes.add(EcoreHelper.getEClass(pkg, "Category"));

		Response response = callWrite("POST", "/Product", "{\"@iot.id\":\"p9\",\"name\":\"Tea\","
				+ "\"category\":{\"name\":\"Drinks\"},\"accessories\":[{\"@iot.id\":\"p1\"},{\"name\":\"Cup\"}]}",
				"application/json");
		assertEquals(201, response.status(), response.body());
		assertEquals(List.of("Drinks", "Tea"), created.stream()
				.map(e -> e.eGet(e.eClass().getEStructuralFeature("name"))).toList(),
				"the new single-valued target first, then the entity");
		EObject product = created.get(1);
		assertEquals("p9", product.eGet(productClass.getEStructuralFeature("id")));
		EObject category = (EObject) product.eGet(productClass.getEStructuralFeature("category"));
		assertEquals("g1", category.eGet(category.eClass().getEStructuralFeature("id")),
				"the entity references the created category by its key");
		assertEquals(List.of("p1"), accessoriesOf(product).stream()
				.map(a -> a.eGet(productClass.getEStructuralFeature("id"))).toList(),
				"the linked accessory stays a reference");
		assertEquals(List.of("'p9'→accessories+g2"), linkCalls, "the new accessory is created inside the navigation");
		assertEquals("Cup", lastRelated.get().eGet(productClass.getEStructuralFeature("name")));
	}

	@Test
	@DisplayName("#117: linking only, and a key value that contradicts the key")
	void keyValueLinks() throws Exception {
		speakProfile();
		Response linked = callWrite("POST", "/Product", "{\"name\":\"x\",\"category\":{\"@iot.id\":\"c1\"}}",
				"application/json");
		assertEquals(201, linked.status(), linked.body());
		assertEquals(1, created.size(), "nothing but the entity is created");
		EObject category = (EObject) created.get(0).eGet(productClass.getEStructuralFeature("category"));
		assertEquals("c1", category.eGet(category.eClass().getEStructuralFeature("id")));

		assertEquals(400, callWrite("POST", "/Product", "{\"@iot.id\":\"p9\",\"id\":\"p8\"}", "application/json")
				.status());
	}

	/** A profile that shows {@code name} as JSON (#118). */
	private final class JsonProfile implements WireProfile {
		private final WireProperty json = WireMappingFactory.eINSTANCE.createWireProperty();

		JsonProfile() {
			json.setName("name");
			json.getParts().add((EAttribute) productClass.getEStructuralFeature("name"));
		}

		@Override
		public ControlNames controls() {
			return testProfile.controls();
		}

		@Override
		public String propertyMember(EStructuralFeature property) {
			return property.getName();
		}

		@Override
		public boolean structuredRawValue() {
			return true;
		}

		@Override
		public Optional<WireMapping> mapping() {
			ClassMapping product = WireMappingFactory.eINSTANCE.createClassMapping();
			product.setEClass(productClass);
			product.getProperties().add(json);
			WireMapping mapping = WireMappingFactory.eINSTANCE.createWireMapping();
			mapping.getClasses().add(product);
			return Optional.of(mapping);
		}

		@Override
		public Optional<WirePropertyHandler> handler(WireProperty property) {
			return Optional.of(new JsonTextHandler((EAttribute) productClass.getEStructuralFeature("name")));
		}
	}

	@Test
	@DisplayName("#118: a JSON-valued property is JSON on the wire, read and written as such")
	void jsonValuedProperty() throws Exception {
		servlet.setWireProfile(new JsonProfile());
		servlet.activate(Map.of("odata.max.body.size", "256"));
		backendResult = List.of(product("p1", "{\"owner\":\"pool\",\"n\":[1,2]}", "1.20", null));

		String body = get("/Product", Map.of()).body();
		assertTrue(body.contains("\"name\":{\"owner\":\"pool\",\"n\":[1,2]}"), body);
		assertEquals("{\"name\":{\"owner\":\"pool\",\"n\":[1,2]}}", get("/Product('p1')/name", Map.of()).body());
		assertEquals("{\"owner\":\"pool\",\"n\":[1,2]}", get("/Product('p1')/name/$value", Map.of()).body());
		assertEquals(501, get("/Product", Map.of("$filter", "name eq 'x'")).status());

		assertEquals(201, callWrite("POST", "/Product", "{\"id\":\"p9\",\"name\":{\"b\":[true]}}",
				"application/json").status());
		assertEquals("{\"b\":[true]}", lastWritePayload.get().eGet(productClass.getEStructuralFeature("name")));
		assertEquals(400, callWrite("POST", "/Product", "{\"id\":\"p9\",\"name\":\"text\"}", "application/json")
				.status(), "a JSON-valued property takes an object or an array");

		backendResult = List.of(product("p1", "{\"broken\":", "1.20", null));
		assertEquals(500, get("/Product('p1')/name", Map.of()).status(), "stored text is never passed on unchecked");
	}

	@Test
	@DisplayName("#120: a navigation collection pages with count and next link, an expansion with a next link")
	void partialCollections() throws Exception {
		EObject product = product("p1", "Milk", "1.20", null);
		for (String id : List.of("a1", "a2", "a3")) {
			accessoriesOf(product).add(product(id, "Accessory " + id, null, null));
		}
		backendResult = List.of(product);

		String page = get("/Product('p1')/accessories", Map.of("$top", "2", "$count", "true")).body();
		assertTrue(page.contains("\"@odata.count\":3"), page);
		assertTrue(page.contains("\"@odata.nextLink\":\"/odata/Product('p1')/accessories?$skip=2&"), page);
		assertTrue(page.contains("$top=2"), page);
		String last = get("/Product('p1')/accessories", Map.of("$top", "2", "$skip", "2")).body();
		assertFalse(last.contains("nextLink"), "the last page has no next link: " + last);

		String expanded = get("/Product", Map.of("$expand", "accessories($top=1;$orderby=id desc)")).body();
		assertTrue(expanded.contains("\"accessories@odata.nextLink\":\"Product('p1')/accessories?$skip=1&$top=1"
				+ "&$orderby=id+desc\""), expanded);
		assertFalse(get("/Product", Map.of("$expand", "accessories($top=3)")).body().contains("nextLink"),
				"a complete expansion has no next link");

		speakProfile();
		String sta = get("/Product", Map.of("$expand", "accessories($top=2)")).body();
		assertTrue(sta.contains("\"accessories@iot.nextLink\":\"https://h.example/sta/v1.1/Product('p1')/accessories"
				+ "?$skip=2&$top=2\""), sta);
	}

	@Test
	@DisplayName("#157: $top=0 is a complete empty page — no @odata.nextLink back to the same request")
	void topZeroIsComplete() throws Exception {
		EObject milk = product("p1", "Milk", "1.20", null);
		for (String id : List.of("a1", "a2", "a3")) {
			accessoriesOf(milk).add(product(id, "Accessory " + id, null, null));
		}
		backendResult = List.of(milk, product("p2", "Cheese", "4.50", null));

		// the ordinary "how many are there?" request: a count, nothing else, and an END
		Response count = get("/Product", Map.of("$top", "0", "$count", "true"));
		assertEquals(200, count.status(), count.body());
		assertTrue(count.body().contains("\"@odata.count\":2"), count.body());
		assertTrue(count.body().contains("\"value\":[]"), "the client asked for nothing: " + count.body());
		assertFalse(count.body().contains("nextLink"), "a complete page has no link: " + count.body());

		// $apply pages the same way (rows instead of entities)
		applyResult = List.of(Map.of("n", 2L));
		Response applied = get("/Product", Map.of("$apply", "aggregate($count as n)",
				"$top", "0", "$count", "true"));
		assertEquals(200, applied.status(), applied.body());
		assertTrue(applied.body().contains("\"value\":[]"), applied.body());
		assertFalse(applied.body().contains("nextLink"), "a complete row page has no link: " + applied.body());

		// a walked navigation collection and a nested expansion page the same way (#120)
		String nav = get("/Product('p1')/accessories", Map.of("$top", "0", "$count", "true")).body();
		assertTrue(nav.contains("\"@odata.count\":3"), nav);
		assertFalse(nav.contains("nextLink"), "a complete navigation page has no link: " + nav);
		String expanded = get("/Product", Map.of("$expand", "accessories($top=0)")).body();
		assertFalse(expanded.contains("nextLink"), "a complete expansion has no link: " + expanded);

		// the guard does not disable paging: a page SHORTER than the result still links on
		Response partial = get("/Product", Map.of("$top", "1"));
		assertTrue(partial.body().contains("\"@odata.nextLink\""), partial.body());
		assertTrue(get("/Product('p1')/accessories", Map.of("$top", "2")).body().contains("nextLink"),
				"a partial navigation page still links on");
		assertTrue(get("/Product", Map.of("$expand", "accessories($top=1)")).body().contains("nextLink"),
				"a partial expansion still links on");
	}
}
