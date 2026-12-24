package graal.systems.code.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.code.LowCodeTemplate;
import reactor.core.publisher.Flux;

/**
 * The source of the low-code templates: all the versions of all the templates. The catalog is GLOBAL
 * (the same for all tenants, shipped with graal-api); the permission to read it is checked in the
 * domain, on the caller's tenant.
 */
public interface TemplateCatalogAdapter {

    Flux<LowCodeTemplate> findTemplates();
}
