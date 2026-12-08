package com.iflytek.skillhub.githubsync;

import java.util.List;

public interface RegistrySourceRepository {
    List<RegistrySource> findEnabled();

    List<RegistrySource> findAll();

    java.util.Optional<RegistrySource> findById(long sourceId);

    /** @return whether the source existed and its status was updated */
    boolean updateStatus(long sourceId, String status);

    /** @return whether the source existed and the upstream skill count snapshot was stored */
    boolean recordLastTotal(long sourceId, int lastTotal);
}
