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
package org.eclipse.fennec.codec.jsonschema.v2.converter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.fennec.codec.jsonschema.model.Schema;
import org.eclipse.fennec.codec.jsonschema.v2.converter.JsonSchemaConversionDiagnostic.Code;
import org.eclipse.fennec.codec.jsonschema.v2.model.SchemaJson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code allOf} of a single {@code $ref} on a property is that {@code $ref} - the OpenAPI 3.0 form of a
 * reference with a description or {@code nullable} (spec 22 §4, issue #346).
 */
@DisplayName("JSON Schema → Ecore: allOf on a property")
class PropertyAllOfTest {

	private static final JsonMapper MAPPER = JsonMapper.builder().build();

	private static final String DEFINITIONS = """
			{
			  "Pet": {"type": "object", "properties": {"name": {"type": "string"}}},
			  "Color": {"type": "string", "enum": ["red", "green"]},
			  "Answer": {
			    "type": "object",
			    "properties": {
			      "wrapped": {"type": "array", "items": {"allOf": [{"$ref": "#/components/schemas/Pet"}]}},
			      "direct": {"type": "array", "items": {"$ref": "#/components/schemas/Pet"}},
			      "single": {"allOf": [{"$ref": "#/components/schemas/Pet"}]},
			      "described": {"allOf": [{"$ref": "#/components/schemas/Pet"}], "description": "the pet", "nullable": true},
			      "nullableMember": {"allOf": [{"$ref": "#/components/schemas/Pet"}, {"nullable": true}]},
			      "color": {"allOf": [{"$ref": "#/components/schemas/Color"}]},
			      "two": {"allOf": [{"$ref": "#/components/schemas/Pet"}, {"$ref": "#/components/schemas/Color"}]},
			      "constrained": {"allOf": [{"$ref": "#/components/schemas/Pet"}], "minProperties": 1}
			    }
			  }
			}
			""";

	@Test
	@DisplayName("a single $ref in allOf is the referenced class, also as array items")
	void singleRef() {
		EPackage ePackage = convert(definitions());
		EClass pet = (EClass) ePackage.getEClassifier("Pet");
		EClass answer = (EClass) ePackage.getEClassifier("Answer");

		EReference wrapped = assertInstanceOf(EReference.class, answer.getEStructuralFeature("wrapped"));
		assertSame(pet, wrapped.getEType());
		assertTrue(wrapped.isMany());
		assertTrue(wrapped.isContainment());

		EReference direct = (EReference) answer.getEStructuralFeature("direct");
		assertSame(pet, direct.getEType());

		EReference single = assertInstanceOf(EReference.class, answer.getEStructuralFeature("single"));
		assertSame(pet, single.getEType());
		assertFalse(single.isMany());
		assertTrue(single.isContainment());
	}

	@Test
	@DisplayName("the annotations around the allOf belong to the feature")
	void annotationsAround() {
		EPackage ePackage = convert(definitions());
		EClass answer = (EClass) ePackage.getEClassifier("Answer");

		EReference described = assertInstanceOf(EReference.class, answer.getEStructuralFeature("described"));
		assertSame(ePackage.getEClassifier("Pet"), described.getEType());
		assertTrue(described.isUnsettable(), "nullable: true");
		assertEquals("the pet", described.getEAnnotation("http://www.eclipse.org/emf/2002/GenModel")
				.getDetails().get("documentation"));
	}

	@Test
	@DisplayName("a member with only annotations belongs to the feature as well (#354)")
	void annotationsInAnotherMember() {
		EPackage ePackage = convert(definitions());
		EClass answer = (EClass) ePackage.getEClassifier("Answer");

		EReference reference = assertInstanceOf(EReference.class, answer.getEStructuralFeature("nullableMember"));
		assertSame(ePackage.getEClassifier("Pet"), reference.getEType());
		assertTrue(reference.isUnsettable(), "nullable: true");
	}

	@Test
	@DisplayName("a single $ref to an enum in allOf is an attribute of that enum")
	void singleRefToEnum() {
		EPackage ePackage = convert(definitions());
		EClass answer = (EClass) ePackage.getEClassifier("Answer");

		EAttribute color = assertInstanceOf(EAttribute.class, answer.getEStructuralFeature("color"));
		assertSame(ePackage.getEClassifier("Color"), color.getEType());
	}

	@Test
	@DisplayName("another allOf on a property stays untyped and is reported")
	void otherAllOfReported() {
		JsonSchemaToEPackageConverter converter = new JsonSchemaToEPackageConverter();
		EPackage ePackage = converter.convertDefinitions(definitions());
		EClass answer = (EClass) ePackage.getEClassifier("Answer");

		for (String name : List.of("two", "constrained")) {
			EStructuralFeature feature = answer.getEStructuralFeature(name);
			assertSame(EcorePackage.Literals.EJAVA_OBJECT, feature.getEType(), name);
			assertTrue(converter.getDiagnostics().stream()
					.anyMatch(d -> d.getCode() == Code.UNTYPED_FEATURE && d.getLocation().endsWith("Answer/" + name)),
					name + ": " + converter.getDiagnostics());
		}
		assertEquals(2, converter.getDiagnostics().stream().filter(d -> d.getCode() == Code.UNTYPED_FEATURE).count(),
				converter.getDiagnostics().toString());
	}

	@Test
	@DisplayName("unwrapSingleRefAllOf leaves other schemas as they are")
	void unwrapHelper() {
		JsonNode single = MAPPER.readTree("{\"allOf\":[{\"$ref\":\"#/a\"}],\"description\":\"d\"}");
		JsonNode unwrapped = JsonSchemaToEPackageConverter.unwrapSingleRefAllOf(single);
		assertEquals(MAPPER.readTree("{\"$ref\":\"#/a\",\"description\":\"d\"}"), unwrapped);

		JsonNode members = MAPPER.readTree(
				"{\"allOf\":[{\"description\":\"m\",\"nullable\":true},{\"$ref\":\"#/a\"}],\"description\":\"d\"}");
		assertEquals(MAPPER.readTree("{\"$ref\":\"#/a\",\"nullable\":true,\"description\":\"d\"}"),
				JsonSchemaToEPackageConverter.unwrapSingleRefAllOf(members));

		for (String other : List.of("{\"allOf\":[{\"$ref\":\"#/a\"},{\"type\":\"object\"}]}",
				"{\"allOf\":[{\"nullable\":true}]}", "{\"allOf\":[{\"$ref\":\"#/a\"},true]}",
				"{\"allOf\":[{\"$ref\":\"#/a\"},{\"$ref\":\"#/b\"}]}",
				"{\"allOf\":[{\"$ref\":\"#/a\"}],\"properties\":{}}",
				"{\"allOf\":[{\"type\":\"string\"}]}",
				"{\"allOf\":[{\"$ref\":\"#/a\",\"required\":[\"x\"]}]}",
				"{\"$ref\":\"#/a\"}")) {
			JsonNode node = MAPPER.readTree(other);
			assertSame(node, JsonSchemaToEPackageConverter.unwrapSingleRefAllOf(node), other);
		}
	}

	private static EPackage convert(Map<String, Schema> definitions) {
		return new JsonSchemaToEPackageConverter().convertDefinitions(definitions);
	}

	private static Map<String, Schema> definitions() {
		JsonNode json = MAPPER.readTree(DEFINITIONS);
		Map<String, Schema> definitions = new LinkedHashMap<>();
		json.properties().forEach(entry -> definitions.put(entry.getKey(), SchemaJson.read(entry.getValue())));
		return definitions;
	}
}
