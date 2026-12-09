package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Set;

/**
 * Ce qu'un {@code PATCH} ou un {@code PUT} SCIM change à un groupe. Un champ {@code null} reste inchangé ;
 * {@code replaceMembers} non nul remplace TOUS les membres ({@code PUT}, {@code replace} de {@code members}), puis
 * {@code removeMembers} et {@code addMembers} s'appliquent.
 */
public record ScimGroupChange(String displayName, String externalId, Set<String> replaceMembers,
                              Set<String> addMembers, Set<String> removeMembers) {
}
