package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Map;

@RequiredArgsConstructor
public class NoticeMessageService {

    private final RbacService rbacService;
    private Map<String, NoticeMessage> data = new HashMap<>();

    public Flux<NoticeMessage> findAll(Tenant tenant) {
        return Flux.fromIterable(this.data.values())
                .filterWhen(i -> this.rbacService.hasPermission(tenant, i, "/message/read"));
    }

    public Mono<NoticeMessage> findById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, "noticemessage", id, "/message/read",
                Mono.just(this.data.get(id)));
    }

    public Mono<NoticeMessage> save(Tenant tenant, NoticeMessage noticeMessage) {
        return this.rbacService.doIfPermission(tenant, noticeMessage, "/message/admin",
                Mono.fromCallable(() -> {
                    this.data.put(noticeMessage.getId(), noticeMessage);
                    return noticeMessage;
                }));
    }

    public NoticeMessage internalSave(NoticeMessage noticeMessage) {
        return this.data.put(noticeMessage.getId(), noticeMessage);
    }
}
