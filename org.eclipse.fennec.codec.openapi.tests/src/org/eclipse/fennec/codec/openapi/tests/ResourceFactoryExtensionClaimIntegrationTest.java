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
package org.eclipse.fennec.codec.openapi.tests;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import java.util.Map;

import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.fennec.codec.openapi.OpenApiResourceFactoryImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.osgi.test.common.annotation.InjectService;
import org.osgi.test.junit5.context.BundleContextExtension;
import org.osgi.test.junit5.service.ServiceExtension;

/**
 * The {@code openapi} file extension belongs to the converter, not to the generated model.
 * <p>
 * The second instance of issue #344, found while fixing the first: {@code codec.openapi} has
 * {@code org.eclipse.fennec.openapi.model} on its buildpath, so the two always resolve into the
 * same framework, and both claimed {@code openapi} -
 * {@code OpenApiResourceFactoryComponent} for the converter, {@code OpenApiEPackageConfigurator}
 * for the generated XMI factory. {@code DefaultResourceFactoryRegistryComponent#addFactory}
 * overwrites without ranking or warning, so the winner was whichever registered last.
 * </p>
 *
 * @see org.eclipse.fennec.codec.jsonschema.tests.ResourceFactoryExtensionClaimIntegrationTest
 */
@DisplayName("The openapi extension is served by the converter, not by the model")
@ExtendWith(BundleContextExtension.class)
@ExtendWith(ServiceExtension.class)
class ResourceFactoryExtensionClaimIntegrationTest {

	private static final String MODEL_EXTENSION = "openapimodel";

	@InjectService
	Resource.Factory.Registry factoryRegistry;

	@Test
	@DisplayName("the registry maps the extension to the converter's factory")
	void theConverterHoldsTheExtension() {
		Object factory = factoryRegistry.getExtensionToFactoryMap()
				.get(OpenApiResourceFactoryImpl.FILE_EXTENSION);
		assertInstanceOf(OpenApiResourceFactoryImpl.class, factory,
				"'" + OpenApiResourceFactoryImpl.FILE_EXTENSION
						+ "' has to resolve to the converter's factory");
	}

	@Test
	@DisplayName("the generated model factory stays registered, under its own extension")
	void theModelKeepsItsOwnExtension() {
		Map<String, Object> extensions = factoryRegistry.getExtensionToFactoryMap();
		Object modelFactory = extensions.get(MODEL_EXTENSION);

		assertNotNull(modelFactory,
				"the model's generated factory should still be reachable, under '"
						+ MODEL_EXTENSION + "'");
		assertNotSame(extensions.get(OpenApiResourceFactoryImpl.FILE_EXTENSION), modelFactory,
				"the two factories must not share an extension");
	}
}
