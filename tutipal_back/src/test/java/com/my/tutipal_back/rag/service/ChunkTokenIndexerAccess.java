package com.my.tutipal_back.rag.service;

import com.my.tutipal_back.materials.service.MaterialIndexed;

/** Test-only bridge to the package-private listener method (used by the repository-package Postgres test). */
public final class ChunkTokenIndexerAccess {

    private ChunkTokenIndexerAccess() {
    }

    public static void indexed(ChunkTokenIndexer indexer, long sessionId, long materialId) {
        indexer.onMaterialIndexed(new MaterialIndexed(sessionId, materialId));
    }
}
