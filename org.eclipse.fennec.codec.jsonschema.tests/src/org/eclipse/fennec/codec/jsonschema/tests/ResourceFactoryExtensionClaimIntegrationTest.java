/********************************************************************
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
 ********************************************************************/
package org.eclipse.fennec.codec.jsonschema.tests;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.fennec.codec.jsonschema.v2.JsonSchemaResourceFactoryImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.osgi.test.common.annotation.InjectService;
import org.osgi.test.junit5.context.BundleContextExtension;
import org.osgi.test.junit5.service.ServiceExtension;

/**
 * The {@code jsonschema} file extension belongs to the converter, not to the generated model
 * (issue #344).
 * <p>
 * {@code org.eclipse.fennec.codec.jsonschema.model} is on the converter bundle's buildpath, so
 * the two are always resolved into the same framework. While both claimed {@code jsonschema},
 * {@code DefaultResourceFactoryRegistryComponent#addFactory} - a plain {@code Map.put} with no
 * {@code service.ranking} and no warning - left the winner to bind order: whichever factory
 * service appeared last. The generated model's factory writes Ecore XMI, so when it won,
 * {@code createResource(<name>.jsonschema).save(...)} silently emitted XMI where callers
 * expected a JSON schema.
 * </p>
 * <p>
 * The suite kept passing through that defect, because the converter's component waits for
 * {@code MetadataService} and {@code CodecValueRegistry} and therefore happened to register
 * last. These tests do not depend on that accident: the extensions are now disjoint, and that
 * is what is asserted here.
 * </p>
 */
@DisplayName("The jsonschema extension is served by the converter, not by the model")
@ExtendWith(BundleContextExtension.class)
@ExtendWith(ServiceExtension.class)
class ResourceFactoryExtensionClaimIntegrationTest {

	private static final String CONVERTER_EXTENSION = "jsonschema";
	private static final String MODEL_EXTENSION = "jsonschemamodel";

	@InjectService
	ResourceSet resourceSet;

	@InjectService
	Resource.Factory.Registry factoryRegistry;

	@Test
	@DisplayName("saving an EClass through a .jsonschema URI writes JSON, not Ecore XMI")
	void savingThroughTheExtensionWritesJsonSchema() throws IOException {
		// The reproduction from issue #344, as the MCP tool provider does it.
		EClass eClass = EcoreFactory.eINSTANCE.createEClass();
		eClass.setName("SearchByIndexRange");
		EAttribute index = EcoreFactory.eINSTANCE.createEAttribute();
		index.setName("index");
		index.setEType(EcorePackage.Literals.EINT);
		eClass.getEStructuralFeatures().add(index);

		Resource resource = resourceSet.createResource(URI.createURI("issue344." + CONVERTER_EXTENSION));
		resource.getContents().add(EcoreUtil.copy(eClass));

		ByteArrayOutputStream out = new ByteArrayOutputStream();
		resource.save(out, Collections.emptyMap());
		String written = out.toString(StandardCharsets.UTF_8).trim();

		assertFalse(written.startsWith("<?xml"),
				"a .jsonschema URI produced Ecore XMI - the generated model's factory won the"
						+ " extension again: " + written);
		assertTrue(written.startsWith("{"),
				"expected a JSON schema document, got: " + written);
		assertTrue(written.contains("\"index\""),
				"the written schema should describe the EClass' feature, got: " + written);
	}

	@Test
	@DisplayName("the registry maps the extension to the converter's factory")
	void theConverterHoldsTheExtension() {
		Object factory = factoryRegistry.getExtensionToFactoryMap().get(CONVERTER_EXTENSION);
		assertInstanceOf(JsonSchemaResourceFactoryImpl.class, factory,
				"'" + CONVERTER_EXTENSION + "' has to resolve to the converter's factory");
	}

	@Test
	@DisplayName("the generated model factory stays registered, under its own extension")
	void theModelKeepsItsOwnExtension() {
		Map<String, Object> extensions = factoryRegistry.getExtensionToFactoryMap();
		Object modelFactory = extensions.get(MODEL_EXTENSION);

		assertNotNull(modelFactory,
				"the model's generated factory should still be reachable, under '"
						+ MODEL_EXTENSION + "'");
		assertNotSame(extensions.get(CONVERTER_EXTENSION), modelFactory,
				"the two factories must not share an extension");
	}
}
