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
package org.eclipse.fennec.codec.metadata.type;

import static org.eclipse.fennec.codec.metadata.provider.CodecAnnotationConstants.INLINE_MAPPING_SOURCE;
import static org.eclipse.fennec.codec.metadata.provider.CodecAnnotationConstants.KEY_FALLBACK_ECLASS;
import static org.eclipse.fennec.codec.metadata.provider.CodecAnnotationConstants.KEY_FALLBACK_STRATEGY;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.ecore.EAnnotation;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.fennec.codec.metadata.provider.CodecAspectProvider;
import org.eclipse.fennec.emf.osgi.metadata.MetadataServices;
import org.eclipse.fennec.emf.osgi.metadata.MetadataWhiteboard;
import org.eclipse.fennec.emf.osgi.model.metadata.AspectEntry;
import org.eclipse.fennec.emf.osgi.model.metadata.ClassMetadata;
import org.eclipse.fennec.emf.osgi.model.metadata.MetadataFactory;
import org.eclipse.fennec.emf.osgi.model.metadata.PackageMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Discriminator views are built and read while other threads register and unregister packages
 * (issue #352): the live package list of the registry must never be iterated unguarded.
 */
@DisplayName("Discriminator views while packages come and go (#352)")
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ConcurrentPackageRegistrationTest {

    private MetadataWhiteboard metadataService;
    private EPackage leafPackage;
    private EPackage holderPackage;
    private String mapId;

    @BeforeEach
    void setUp() {
        metadataService = MetadataServices.createWhiteboard(new CodecAspectProvider());
        leafPackage = buildPackage("leaf");
        holderPackage = buildPackage("holder");
        // A class of the same name in the package carrying the mapping would win
        holderPackage.getEClassifiers().clear();

        EReference items = EcoreFactory.eINSTANCE.createEReference();
        items.setName("items");
        items.setEType(entityOf(leafPackage));
        items.setContainment(true);
        EAnnotation inline = EcoreFactory.eINSTANCE.createEAnnotation();
        inline.setSource(INLINE_MAPPING_SOURCE);
        inline.getDetails().put("leaf", leafPackage.getNsURI() + "#//Entity");
        inline.getDetails().put(KEY_FALLBACK_STRATEGY, "FALLBACK");
        inline.getDetails().put(KEY_FALLBACK_ECLASS, leafPackage.getNsURI() + "#//Entity");
        items.getEAnnotations().add(inline);
        EClass holder = EcoreFactory.eINSTANCE.createEClass();
        holder.setName("Holder");
        holder.getEStructuralFeatures().add(items);
        holderPackage.getEClassifiers().add(holder);
        mapId = EcoreUtil.getURI(items).toString();
    }

    private void registerModel() {
        metadataService.registerPackage(leafPackage);
        metadataService.registerPackage(holderPackage);
    }

    @Test
    @DisplayName("the service-wide view can be built")
    void fromMetadataService() throws Exception {
        registerModel();
        whilePackagesComeAndGo(() -> TypeDiscriminatorService.fromMetadataService(metadataService));
    }

    @Test
    @DisplayName("the per-load view can be composed")
    void composedFor() throws Exception {
        registerModel();
        whilePackagesComeAndGo(() -> TypeDiscriminatorService.composedFor(metadataService, null));
    }

    @Test
    @DisplayName("composing does not deadlock with a handler that evicts views")
    void composedForWithEvictingHandler() throws Exception {
        metadataService.addMetadataHandler(new TypeDiscriminatorService());
        registerModel();
        whilePackagesComeAndGo(() -> TypeDiscriminatorService.composedFor(metadataService, null));
    }

    @Test
    @DisplayName("a fallback class resolves through a composed view")
    void fallbackThroughComposedView() throws Exception {
        registerModel();
        TypeDiscriminatorService service = TypeDiscriminatorService.composedFor(metadataService, null);
        whilePackagesComeAndGo(() -> assertSame(entityOf(leafPackage),
                service.resolve(mapId, "unmapped", uri -> null)));
    }

    @Test
    @DisplayName("a fallback class resolves through a handler-managed service")
    void fallbackThroughHandler() throws Exception {
        TypeDiscriminatorService service = new TypeDiscriminatorService();
        metadataService.addMetadataHandler(service);
        registerModel();
        whilePackagesComeAndGo(() -> assertSame(entityOf(leafPackage),
                service.resolve(mapId, "unmapped", uri -> null)));
    }

    @Test
    @DisplayName("a handler added late resolves mappings into packages replayed after it")
    void lateHandlerResolvesForwardReferences() {
        metadataService.registerPackage(holderPackage);
        metadataService.registerPackage(leafPackage);
        TypeDiscriminatorService service = new TypeDiscriminatorService();
        metadataService.addMetadataHandler(service);

        assertSame(entityOf(leafPackage), service.getEClass(mapId, "leaf"));
    }

    @Test
    @DisplayName("a handler-managed service forgets an unregistered package")
    void handlerForgetsUnregisteredPackage() {
        TypeDiscriminatorService service = new TypeDiscriminatorService();
        metadataService.addMetadataHandler(service);
        registerModel();

        metadataService.unregisterPackage(leafPackage);

        assertThrows(IllegalStateException.class, () -> service.resolve(mapId, "unmapped", uri -> null));
    }

    @Test
    @DisplayName("the service-wide view can be built while aspects change (#355)")
    void fromMetadataServiceWhileAspectsChange() throws Exception {
        PackageMetadata leaf = metadataService.registerPackage(leafPackage).orElseThrow();
        whileAspectsComeAndGo(leaf, () -> TypeDiscriminatorService.fromMetadataService(metadataService));
    }

    @Test
    @DisplayName("the per-load view can be composed while aspects change (#355)")
    void composedForWhileAspectsChange() throws Exception {
        PackageMetadata leaf = metadataService.registerPackage(leafPackage).orElseThrow();
        TypeDiscriminatorService evicting = new TypeDiscriminatorService();
        whileAspectsComeAndGo(leaf, () -> {
            evicting.unregisterPackage(leaf);
            TypeDiscriminatorService.composedFor(metadataService, null);
        });
    }

    @Test
    @DisplayName("the view of a package that is no longer registered is not cached")
    void viewOfUnregisteredPackageIsNotCached() {
        PackageMetadata leaf = metadataService.registerPackage(leafPackage).orElseThrow();
        metadataService.unregisterPackage(leafPackage);

        assertNotSame(TypeDiscriminatorService.perPackageView(leaf, metadataService),
                TypeDiscriminatorService.perPackageView(leaf, metadataService));
    }

    private static EClass entityOf(EPackage ePackage) {
        return (EClass) ePackage.getEClassifier("Entity");
    }

    /**
     * Runs the reader repeatedly while another thread registers and unregisters packages, and
     * fails with whatever the reader throws.
     */
    private void whilePackagesComeAndGo(Runnable reader) throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch churning = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> churn = executor.submit(() -> {
            List<EPackage> coming = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                coming.add(buildPackage("churn" + i));
            }
            while (!stop.get()) {
                coming.forEach(metadataService::registerPackage);
                churning.countDown();
                coming.forEach(metadataService::unregisterPackage);
            }
        });
        try {
            assertTrue(churning.await(10, TimeUnit.SECONDS), "the churn thread must be running");
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
            while (System.nanoTime() < end) {
                reader.run();
            }
        } finally {
            stop.set(true);
            executor.shutdown();
        }
        churn.get(10, TimeUnit.SECONDS);
    }

    /**
     * Runs the reader repeatedly while another thread adds and removes the aspect of another
     * contributor. The entries in front of the codec aspect keep the reader iterating.
     */
    private void whileAspectsComeAndGo(PackageMetadata packageMetadata, Runnable reader) throws Exception {
        List<EList<AspectEntry>> lists = new ArrayList<>();
        for (ClassMetadata classMetadata : packageMetadata.getClasses()) {
            lists.add(classMetadata.getAspects());
            classMetadata.getFeatures().forEach(feature -> lists.add(feature.getAspects()));
        }
        metadataService.update(() -> lists.forEach(list -> {
            for (int i = 0; i < 200; i++) {
                list.add(0, foreignEntry());
            }
        }));
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch churning = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> churn = executor.submit(() -> {
            while (!stop.get()) {
                metadataService.update(() -> lists.forEach(list -> list.add(0, foreignEntry())));
                churning.countDown();
                metadataService.update(() -> lists.forEach(list -> list.remove(0)));
            }
        });
        try {
            assertTrue(churning.await(10, TimeUnit.SECONDS), "the churn thread must be running");
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
            while (System.nanoTime() < end) {
                reader.run();
            }
        } finally {
            stop.set(true);
            executor.shutdown();
        }
        churn.get(10, TimeUnit.SECONDS);
    }

    private static AspectEntry foreignEntry() {
        AspectEntry entry = MetadataFactory.eINSTANCE.createAspectEntry();
        entry.setTypeId("another.contributor");
        return entry;
    }

    private static EPackage buildPackage(String name) {
        EPackage pkg = EcoreFactory.eINSTANCE.createEPackage();
        pkg.setName(name);
        pkg.setNsPrefix(name);
        pkg.setNsURI("http://example.org/concurrent/" + name);
        EClass entity = EcoreFactory.eINSTANCE.createEClass();
        entity.setName("Entity");
        EAttribute attribute = EcoreFactory.eINSTANCE.createEAttribute();
        attribute.setName("name");
        attribute.setEType(EcorePackage.Literals.ESTRING);
        entity.getEStructuralFeatures().add(attribute);
        pkg.getEClassifiers().add(entity);
        return pkg;
    }
}
