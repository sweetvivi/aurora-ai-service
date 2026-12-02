package com.hub.backend.modules.model.repository;

import com.hub.backend.modules.model.entity.NewApiCatalogGroupKeyEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface NewApiCatalogGroupKeyRepository
        extends JpaRepository<NewApiCatalogGroupKeyEntity, Long> {

    Optional<NewApiCatalogGroupKeyEntity> findByGroupKey(String groupKey);

    List<NewApiCatalogGroupKeyEntity> findAllByOrderByGroupKeyAsc();
}
