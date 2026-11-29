package rw.corebanking.gl;

import java.util.UUID;

public record GlAccount(UUID id, String code, String name, String type, String currency, UUID parentId,
                        String parentCode, boolean postable, boolean manualPosting, boolean active) {}
