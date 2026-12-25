package com.athena.access.service;

import com.athena.org.event.UserAccessChangedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public class OrgUserAccessCacheInvalidator {

    private final AccessPolicyService accessPolicyService;

    public OrgUserAccessCacheInvalidator(AccessPolicyService accessPolicyService) {
        this.accessPolicyService = accessPolicyService;
    }

    @EventListener
    public void onUserAccessChanged(UserAccessChangedEvent event) {
        accessPolicyService.evictUserSnapshotAfterCommit(event.userId());
    }
}
