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
package org.eclipse.fennec.codec.config.bridge;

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
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.fennec.codec.util.MetadataServiceFactory;
import org.eclipse.fennec.emf.osgi.metadata.MetadataWhiteboard;
import org.eclipse.fennec.emf.osgi.model.metadata.AspectEntry;
import org.eclipse.fennec.emf.osgi.model.metadata.ClassMetadata;
import org.eclipse.fennec.emf.osgi.model.metadata.MetadataFactory;
import org.eclipse.fennec.emf.osgi.model.metadata.PackageMetadata;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The annotation properties, computed by every {@code CodecResource} constructor, are built
 * while other threads register and unregister packages (issue #352).
 */
@DisplayName("Annotation properties while packages come and go (#352)")
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ConcurrentAnnotationPropertiesTest {

    private final MetadataWhiteboard metadataService = MetadataServiceFactory.create();

    @Test
    @DisplayName("the annotation properties can be built")
    void buildAnnotationProperties() throws Exception {
        metadataService.registerPackage(buildPackage("stable"));
        whilePackagesComeAndGo(() -> AspectToPropertiesConverter.buildAnnotationProperties(metadataService));
    }

    @Test
    @DisplayName("the annotation properties can be built while aspects change (#355)")
    void buildAnnotationPropertiesWhileAspectsChange() throws Exception {
        PackageMetadata stable = metadataService.registerPackage(buildPackage("stable")).orElseThrow();
        whileAspectsComeAndGo(stable, () -> AspectToPropertiesConverter.buildAnnotationProperties(metadataService));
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
