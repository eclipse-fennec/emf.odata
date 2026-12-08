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
/**
 * The protocol facts of this OData server as public API (#162): the versions it implements, the
 * canonical OASIS specification IRIs for them and the conformance level it claims. Constants
 * only — the package deliberately depends on nothing, so a consumer that merely wants to state
 * {@code dct:conformsTo} does not wire itself to the servlet runtime.
 */
@org.osgi.annotation.bundle.Export
@org.osgi.annotation.versioning.Version("1.0.0")
package org.eclipse.fennec.odata.protocol.api;
