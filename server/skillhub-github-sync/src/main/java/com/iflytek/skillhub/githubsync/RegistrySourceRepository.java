package com.iflytek.skillhub.githubsync;

import java.util.List;

public interface RegistrySourceRepository {
    List<RegistrySource> findEnabled();

    /** @return whether the source existed and its status was updated */
    boolean updateStatus(long sourceId, String status);
}
