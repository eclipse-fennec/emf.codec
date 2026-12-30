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

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.fennec.emf.osgi.metadata.MetadataService;
import org.eclipse.fennec.emf.osgi.model.metadata.MetadataRegistry;
import org.eclipse.fennec.emf.osgi.model.metadata.PackageMetadata;

/**
 * Safe access to the packages registered with a {@link MetadataService} (issue #352).
 * <p>
 * {@link MetadataRegistry#getPackages()} is the live list of the shared registry. Iterating it
 * fails with a {@code ConcurrentModificationException} as soon as another thread registers or
 * unregisters a package.
 * </p>
 */
public final class RegisteredPackages {

    private RegisteredPackages() {
        // utility class
    }

    /**
     * Copies the registered packages under the lock that registration takes.
     * <p>
     * Must not be called while holding a lock that a {@code MetadataHandler} callback also
     * takes: callbacks run with the lock of the service held, the opposite order deadlocks.
     * </p>
     *
     * @param metadataService the metadata service
     * @return an immutable copy in registration order, empty if the service has no registry
     */
    public static List<PackageMetadata> snapshot(MetadataService metadataService) {
        Objects.requireNonNull(metadataService, "metadataService must not be null");
        AtomicReference<List<PackageMetadata>> packages = new AtomicReference<>(List.of());
        metadataService.update(() -> {
            MetadataRegistry registry = metadataService.getRegistry();
            if (registry != null) {
                packages.set(List.copyOf(registry.getPackages()));
            }
        });
        return packages.get();
    }
}
