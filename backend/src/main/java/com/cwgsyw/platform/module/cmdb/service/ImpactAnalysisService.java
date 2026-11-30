package com.cwgsyw.platform.module.cmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.cwgsyw.platform.common.BusinessException;
import com.cwgsyw.platform.module.cmdb.dto.impact.*;
import com.cwgsyw.platform.module.cmdb.entity.CiAssociationDef;
import com.cwgsyw.platform.module.cmdb.entity.CiAssociationKind;
import com.cwgsyw.platform.module.cmdb.entity.CiInstance;
import com.cwgsyw.platform.module.cmdb.entity.CiInstanceRel;
import com.cwgsyw.platform.module.cmdb.entity.CiModel;
import com.cwgsyw.platform.module.cmdb.mapper.CiAssociationDefMapper;
import com.cwgsyw.platform.module.cmdb.mapper.CiAssociationKindMapper;
import com.cwgsyw.platform.module.cmdb.mapper.CiInstanceMapper;
import com.cwgsyw.platform.module.cmdb.mapper.CiInstanceRelMapper;
import com.cwgsyw.platform.module.cmdb.mapper.CiModelMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ImpactAnalysisService {

    private static final long TIMEOUT_MS = 5000;
    private static final int CTE_MAX_DEPTH = 3;
    private static final int CTE_MAX_NODES = 200;

    private final CiInstanceMapper ciInstanceMapper;
    private final CiInstanceRelMapper ciInstanceRelMapper;
    private final CiModelMapper ciModelMapper;
    private final CiAssociationKindMapper ciAssociationKindMapper;
    private final CiAssociationDefMapper ciAssociationDefMapper;
    private final JdbcTemplate jdbcTemplate;

    public ImpactAnalysisResultVO analyze(Long rootInstanceId, ImpactAnalysisRequest req, String tenantId) {
        // Validate root instance
        CiInstance root = ciInstanceMapper.selectById(rootInstanceId);
        if (root == null || root.getIsDeleted() || !root.getTenantId().equals(tenantId)) {
            throw new BusinessException(404, "RESOURCE_NOT_FOUND", "实例不存在");
        }

        String direction = req.getDirection() != null ? req.getDirection() : "bidirectional";
        int maxDepth = Math.min(Math.max(req.getMaxDepth() != null ? req.getMaxDepth() : 3, 1), 5);

        // Choose strategy: CTE for small graphs, Java BFS for large ones
        int estimatedNodes = estimateNodeCount(rootInstanceId, maxDepth, tenantId);
        boolean useCte = maxDepth <= CTE_MAX_DEPTH && estimatedNodes < CTE_MAX_NODES;

        long startTime = System.nanoTime();
        ImpactAnalysisResultVO result;
        if (useCte) {
            result = analyzeWithCte(rootInstanceId, direction, maxDepth, tenantId, startTime);
        } else {
            result = analyzeWithJavaBfs(rootInstanceId, direction, maxDepth, tenantId, startTime);
        }

        // Populate root info
        result.setRootId(root.getId());
        result.setRootName(root.getName());
        result.setRootModelId(root.getModelId());
        result.setDirection(direction);
        result.setMaxDepth(maxDepth);

        // Apply permission filtering + enrich node info
        enrichAndFilterNodes(result, tenantId);

        return result;
    }

    // ─── CTE Strategy ──────────────────────────────────────────────────────────

    private ImpactAnalysisResultVO analyzeWithCte(Long rootId, String direction, int maxDepth,
                                                    String tenantId, long startTime) {
        String sql = buildCteSql(direction);
        Object[] parameters = switch (direction) {
            case "downstream", "upstream" -> new Object[]{rootId, rootId, tenantId, maxDepth, tenantId};
            default -> new Object[]{rootId, rootId, rootId, rootId, rootId, tenantId, maxDepth, tenantId};
        };

        List<Map<String, Object>> edgeRows;
        try {
            edgeRows = jdbcTemplate.queryForList(sql, parameters);
        } catch (Exception e) {
            log.warn("CTE impact analysis failed", e);
            throw new IllegalStateException("影响分析查询失败，请稍后重试", e);
        }

        boolean truncated = (System.nanoTime() - startTime) > TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        return buildResult(rootId, edgeRows, truncated);
    }

    private String buildCteSql(String direction) {
        String initialNode = switch (direction) {
            case "downstream" -> "dst_id";
            case "upstream" -> "src_id";
            default -> "CASE WHEN src_id = ? THEN dst_id ELSE src_id END";
        };
        String recursiveJoin = switch (direction) {
            case "downstream" -> "r.src_id = i.node_id";
            case "upstream" -> "r.dst_id = i.node_id";
            default -> "(r.src_id = i.node_id OR r.dst_id = i.node_id)";
        };
        String recursiveNode = switch (direction) {
            case "downstream" -> "r.dst_id";
            case "upstream" -> "r.src_id";
            default -> "CASE WHEN r.src_id = i.node_id THEN r.dst_id ELSE r.src_id END";
        };

        return """
            WITH RECURSIVE impact AS (
                SELECT id, src_id, dst_id, def_id, %s AS node_id,
                       CAST(CONCAT(',', ?, ',', %s, ',') AS CHAR(4000)) AS path, 1 AS depth
                FROM ci_instance_rel
                WHERE %s
                  AND is_deleted = 0 AND tenant_id = ?
                UNION ALL
                SELECT r.id, r.src_id, r.dst_id, r.def_id, %s,
                       CONCAT(i.path, %s, ','), i.depth + 1
                FROM ci_instance_rel r
                INNER JOIN impact i ON %s
                WHERE i.depth < ? AND r.is_deleted = 0 AND r.tenant_id = ?
                  AND LOCATE(CONCAT(',', %s, ','), i.path) = 0
            )
            SELECT DISTINCT src_id AS src, dst_id AS dst, def_id AS kind, node_id, depth
            FROM impact
            """.formatted(initialNode, initialNode, switch (direction) {
                case "downstream" -> "src_id = ?";
                case "upstream" -> "dst_id = ?";
                default -> "(src_id = ? OR dst_id = ?)";
            }, recursiveNode, recursiveNode, recursiveJoin, recursiveNode);
    }

    // ─── Java BFS Strategy ────────────────────────────────────────────────────

    private ImpactAnalysisResultVO analyzeWithJavaBfs(Long rootId, String direction, int maxDepth,
                                                       String tenantId, long startTime) {
        // Queue holds (nodeId, depth)
        LinkedList<long[]> queue = new LinkedList<>();
        queue.add(new long[]{rootId, 0});
        Set<Long> visited = new HashSet<>();
        visited.add(rootId);

        // depth -> nodeIds
        Map<Integer, Set<Long>> depthMap = new TreeMap<>();
        depthMap.computeIfAbsent(0, k -> new LinkedHashSet<>()).add(rootId);

        // Edges collected
        Set<String> seenEdges = new HashSet<>();
        List<ImpactEdgeVO> edges = new ArrayList<>();
        boolean truncated = false;

        while (!queue.isEmpty()) {
            if (System.nanoTime() - startTime > TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)) {
                truncated = true;
                break;
            }

            long[] current = queue.poll();
            long nodeId = current[0];
            int depth = (int) current[1];
            if (depth >= maxDepth) continue;

            List<CiInstanceRel> rels = queryNeighbors(nodeId, direction, tenantId);
            for (CiInstanceRel rel : rels) {
                Long neighborId = getNeighborId(rel, nodeId);
                if (neighborId == null || visited.contains(neighborId)) continue;

                visited.add(neighborId);
                depthMap.computeIfAbsent(depth + 1, k -> new LinkedHashSet<>()).add(neighborId);
                queue.add(new long[]{neighborId, depth + 1});

                // Deduplicate edges
                String edgeKey = rel.getSrcInstanceId() + "-" + rel.getDstInstanceId() + "-" + rel.getDefId();
                if (seenEdges.add(edgeKey)) {
                    ImpactEdgeVO edge = new ImpactEdgeVO();
                    edge.setSrc(rel.getSrcInstanceId());
                    edge.setDst(rel.getDstInstanceId());
                    edge.setKind(rel.getDefId());
                    edges.add(edge);
                }
            }
        }

        // Build layers from depthMap
        List<ImpactLayerVO> layers = new ArrayList<>();
        for (Map.Entry<Integer, Set<Long>> entry : depthMap.entrySet()) {
            layers.add(buildLayer(entry.getKey(), new ArrayList<>(entry.getValue())));
        }

        ImpactAnalysisResultVO result = new ImpactAnalysisResultVO();
        result.setTruncated(truncated);
        result.setLayers(layers);
        result.setEdges(edges);
        return result;
    }

    // ─── Helpers ───────────────────────────────────────────────────────────────

    private int estimateNodeCount(Long rootId, int maxDepth, String tenantId) {
        // Quick count: count direct neighbors and multiply by estimated branching factor
        LambdaQueryWrapper<CiInstanceRel> q = new LambdaQueryWrapper<CiInstanceRel>()
                .eq(CiInstanceRel::getTenantId, tenantId)
                .eq(CiInstanceRel::getIsDeleted, false)
                .and(w -> w.eq(CiInstanceRel::getSrcInstanceId, rootId)
                        .or().eq(CiInstanceRel::getDstInstanceId, rootId));
        long directCount = ciInstanceRelMapper.selectCount(q);
        // Rough estimate: assume constant branching factor
        long estimated = 1;
        for (int d = 0; d < maxDepth; d++) {
            estimated += (long) Math.pow(directCount, d + 1);
        }
        return (int) Math.min(estimated, Integer.MAX_VALUE);
    }

    private List<CiInstanceRel> queryNeighbors(Long nodeId, String direction, String tenantId) {
        LambdaQueryWrapper<CiInstanceRel> q = new LambdaQueryWrapper<CiInstanceRel>()
                .eq(CiInstanceRel::getTenantId, tenantId)
                .eq(CiInstanceRel::getIsDeleted, false);

        switch (direction) {
            case "downstream" -> q.eq(CiInstanceRel::getSrcInstanceId, nodeId);
            case "upstream" -> q.eq(CiInstanceRel::getDstInstanceId, nodeId);
            default -> q.and(w -> w.eq(CiInstanceRel::getSrcInstanceId, nodeId)
                    .or().eq(CiInstanceRel::getDstInstanceId, nodeId));
        }
        return ciInstanceRelMapper.selectList(q);
    }

    private Long getNeighborId(CiInstanceRel rel, Long currentNodeId) {
        if (rel.getSrcInstanceId().equals(currentNodeId)) return rel.getDstInstanceId();
        if (rel.getDstInstanceId().equals(currentNodeId)) return rel.getSrcInstanceId();
        return null;
    }

    private ImpactAnalysisResultVO buildResult(Long rootId, List<Map<String, Object>> edgeRows, boolean truncated) {
        // Collect node IDs and edges from CTE result
        Map<Integer, Set<Long>> depthMap = new TreeMap<>();
        depthMap.computeIfAbsent(0, k -> new LinkedHashSet<>()).add(rootId);

        Set<String> seenEdges = new HashSet<>();
        List<ImpactEdgeVO> edges = new ArrayList<>();
        Set<Long> assignedNodeIds = new HashSet<>();
        assignedNodeIds.add(rootId);

        for (Map<String, Object> row : edgeRows) {
            Long src = ((Number) row.get("src")).longValue();
            Long dst = ((Number) row.get("dst")).longValue();
            String kind = (String) row.get("kind");
            int depth = ((Number) row.get("depth")).intValue();

            Long nodeId = ((Number) row.get("node_id")).longValue();
            if (assignedNodeIds.add(nodeId)) {
                depthMap.computeIfAbsent(depth, k -> new LinkedHashSet<>()).add(nodeId);
            }

            String edgeKey = src + "-" + dst + "-" + kind;
            if (seenEdges.add(edgeKey)) {
                ImpactEdgeVO edge = new ImpactEdgeVO();
                edge.setSrc(src);
                edge.setDst(dst);
                edge.setKind(kind);
                edges.add(edge);
            }
        }

        // Build layers
        List<ImpactLayerVO> layers = new ArrayList<>();
        for (Map.Entry<Integer, Set<Long>> entry : depthMap.entrySet()) {
            layers.add(buildLayer(entry.getKey(), new ArrayList<>(entry.getValue())));
        }

        ImpactAnalysisResultVO result = new ImpactAnalysisResultVO();
        result.setTruncated(truncated);
        result.setLayers(layers);
        result.setEdges(edges);
        return result;
    }

    private ImpactLayerVO buildLayer(int depth, List<Long> nodeIds) {
        ImpactLayerVO layer = new ImpactLayerVO();
        layer.setDepth(depth);
        layer.setNodes(nodeIds.stream().map(id -> {
            ImpactNodeVO node = new ImpactNodeVO();
            node.setId(id);
            return node;
        }).collect(Collectors.toList()));
        return layer;
    }

    /**
     * Enrich nodes with instance data and apply permission filtering.
     * In MVP single-team mode, all nodes are visible. The infrastructure
     * for per-node permission filtering is in place for future multi-tenant.
     */
    private void enrichAndFilterNodes(ImpactAnalysisResultVO result, String tenantId) {
        // Collect all node IDs
        Set<Long> allNodeIds = new HashSet<>();
        for (ImpactLayerVO layer : result.getLayers()) {
            for (ImpactNodeVO node : layer.getNodes()) {
                if (node.getId() != null) allNodeIds.add(node.getId());
            }
        }

        // Batch load instances
        Map<Long, CiInstance> instanceMap = new HashMap<>();
        if (!allNodeIds.isEmpty()) {
            ciInstanceMapper.selectBatchIds(allNodeIds).forEach(inst -> instanceMap.put(inst.getId(), inst));
        }

        // Load model display names
        Map<String, String> modelDisplayNames = new HashMap<>();
        for (CiInstance inst : instanceMap.values()) {
            if (!modelDisplayNames.containsKey(inst.getModelId())) {
                ciModelMapper.findByName(inst.getModelId(), tenantId)
                        .ifPresent(m -> modelDisplayNames.put(m.getModelId(), m.getDisplayName()));
            }
        }

        // Load kind labels for edges (edges carry def_id; resolve via def → kind).
        Map<String, String> kindLabels = loadKindLabels(tenantId);
        Map<String, String> defKindLabels = loadDefKindLabels(tenantId, kindLabels);

        // Enrich nodes
        for (ImpactLayerVO layer : result.getLayers()) {
            for (ImpactNodeVO node : layer.getNodes()) {
                CiInstance inst = instanceMap.get(node.getId());
                if (inst == null || inst.getIsDeleted() || !inst.getTenantId().equals(tenantId)) {
                    // Hidden node (permission filter placeholder for future multi-tenant)
                    node.setId(null);
                    node.setName("[已隐藏]");
                    node.setModelId("hidden");
                    node.setModelName("hidden");
                    continue;
                }
                node.setName(inst.getName());
                node.setModelId(inst.getModelId());
                node.setModelName(modelDisplayNames.getOrDefault(inst.getModelId(), inst.getModelId()));
                node.setStatus(inst.getStatus());
                // Extract businessLevel from fieldsData if present
                if (inst.getFieldsData() != null && inst.getFieldsData().get("business_level") != null) {
                    node.setBusinessLevel(inst.getFieldsData().get("business_level").toString());
                }
            }
        }

        // Enrich edge labels (edges carry def_id; resolve via def → kind name).
        for (ImpactEdgeVO edge : result.getEdges()) {
            edge.setLabel(defKindLabels.getOrDefault(edge.getKind(), edge.getKind()));
        }
    }

    private Map<String, String> loadKindLabels(String tenantId) {
        LambdaQueryWrapper<CiAssociationKind> q = new LambdaQueryWrapper<CiAssociationKind>()
                .eq(CiAssociationKind::getTenantId, tenantId)
                .eq(CiAssociationKind::getIsDeleted, false);
        return ciAssociationKindMapper.selectList(q).stream()
                .collect(Collectors.toMap(CiAssociationKind::getCode, CiAssociationKind::getName, (a, b) -> a));
    }

    /**
     * def_id → 关联种类展示名（经 ci_association_def.kind_id 解析）。边存的是 def_id，
     * 故标签需经此映射，否则回退成裸 def_id。
     */
    private Map<String, String> loadDefKindLabels(String tenantId, Map<String, String> kindLabels) {
        LambdaQueryWrapper<CiAssociationDef> q = new LambdaQueryWrapper<CiAssociationDef>()
                .eq(CiAssociationDef::getTenantId, tenantId)
                .eq(CiAssociationDef::getIsDeleted, false);
        return ciAssociationDefMapper.selectList(q).stream()
                .collect(Collectors.toMap(CiAssociationDef::getDefId,
                        d -> kindLabels.getOrDefault(d.getKindId(), d.getDefId()), (a, b) -> a));
    }
}
