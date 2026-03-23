package Algorithm;                                           // 所属包名
import Class.TokenNode;
import Class.node;                                           // 节点定义
import Gaia.ERGDeviationMap;
import Gaia.ERGPathMap;
import Gaia.GaiaNavigationTools;
import NSP.EncVecTools;
import NSP.StopSet;
import Proxy.CT;
import ckks.*;
import Class.PartialOrder;                                      // SK 需要的候选集合
import org.dom4j.DocumentException;                         // XML 解析异常
import util.JsonUtil;                                       // 读写 JSON 工具
import util.OsmtoJson;                                      // OSM→JSON 转换工具
import java.io.IOException;                                 // IO 异常
import java.util.*;                                         // 集合框架
import java.util.concurrent.ConcurrentHashMap;              // 并发哈希表
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;                          // 并行流工具
import static util.JsonUtil.WriteMapInJson;                 // 导出索引映射
import static util.JsonUtil.getNodeList1;                   // 导入节点列表
import java.io.FileWriter;
import java.io.PrintWriter;

/**
 * 改进版 Floyd-Warshall（优化版）
 * 1. 随机阻塞 5% 的边（blocked[i][j]=true）
 * 2. 对每条阻塞边 i->j 调用 SK 找 DSt，使 i->DSt->j 可通行
 * 3. 结果存入 deviation[i][j]，供后续导航绕行
 * 优化点：邻接表预构建、阻塞边Hash查询、路径缓存、并行计算、SK剪枝
 */
public class Floyd_Warshall {
    private final double[][] graph1;                         // 原始距离矩阵（米）
    private final int LEN;                                   // 节点总数
    private final ConcurrentHashMap<Integer, node> apl;      // 索引→node
    private final ConcurrentHashMap<Long, Integer> Id2Index; // 原始ID→索引
    private final ArrayList<ArrayList<String>> pathlist;     // 路径字符串缓存
    private final int[][] graph;                             // 最终距离矩阵（int）
    private final Set<String> blockedEdgeSet;                // 阻塞边存储（格式："i,j"），O(1)查询
    private int[][] deviation;                               // deviation[i][j] = DSt 索引
    private final int min;                                   // 最小索引下界
    private List<PartialOrder> partialOrders;                // 偏序关系列表
    private final ConcurrentHashMap<Long, TokenNode> idToTokenNode; // ID到TokenNode的映射
    private final ConcurrentMap<String, String> pathCache;   // 路径缓存（key: "start-end"，value: 路径）
    private final List<List<Integer>> adjacencyList;          // 预构建邻接表（索引→邻居列表）
    private static final double DIST_THRESHOLD = 5000.0;     // SK算法候选节点距离阈值（5km，可配置）

    /* 构造方法：传入节点表 + ID→索引映射表 */
    public Floyd_Warshall(ConcurrentHashMap<Integer, node> apl,
                          ConcurrentHashMap<Long, Integer> i2i) {
        this.apl = apl;
        this.LEN = apl.size();
        this.graph1 = new double[LEN][LEN];
        this.graph = new int[LEN][LEN];
        this.pathlist = new ArrayList<>();
        this.Id2Index = i2i;
        this.min = getMinimumIndex(apl);                     // 计算最小索引
        this.partialOrders = new ArrayList<>();
        this.idToTokenNode = new ConcurrentHashMap<>();
        this.blockedEdgeSet = ConcurrentHashMap.newKeySet();  // 线程安全的阻塞边集合
        this.pathCache = new ConcurrentHashMap<>();           // 初始化路径缓存
        this.adjacencyList = new ArrayList<>(LEN);            // 初始化邻接表
        for (int i = 0; i < LEN; i++) {
            adjacencyList.add(new ArrayList<>());
        }
        initializeTokenNodeMapping(); // 初始化TokenNode映射
        prebuildAdjacencyList();      // 预构建邻接表（优化点1）
    }

    /* 预构建邻接表：减少后续邻居查询时间 */
    private void prebuildAdjacencyList() {
        for (Map.Entry<Integer, node> entry : apl.entrySet()) {
            node nd = entry.getValue();
            int from = nd.index;
            if (from < 0 || from >= LEN) continue; // 过滤无效索引
            // 将邻居加入邻接表
            for (int to : nd.Neb) {
                if (to >= 0 && to < LEN) { // 过滤无效邻居索引
                    adjacencyList.get(from).add(to);
                }
            }
        }
        System.out.println("邻接表预构建完成，平均节点度数：" + 
                adjacencyList.stream().mapToInt(List::size).average().orElse(0.0));
    }

    /* 初始化TokenNode映射 */
    private void initializeTokenNodeMapping() {
        for (Map.Entry<Integer, node> entry : apl.entrySet()) {
            node nd = entry.getValue();
            TokenNode tokenNode = new TokenNode();
            tokenNode.setId(nd.id);
            tokenNode.setXEnc(EncVecTools.ckks.encrypt((double) nd.x));
            tokenNode.setYEnc(EncVecTools.ckks.encrypt((double) nd.y));
            idToTokenNode.put(nd.id, tokenNode);
        }
        System.out.println("初始化了 " + idToTokenNode.size() + " 个节点的TokenNode映射");
    }

    /* 添加单个偏序关系 */
    public void addPartialOrder(long precedingNodeId, long succeedingNodeId) {
        TokenNode PSt = idToTokenNode.get(precedingNodeId);
        TokenNode SSt = idToTokenNode.get(succeedingNodeId);
        
        if (PSt != null && SSt != null) {
            // 检查是否已存在相同的偏序关系
            for (PartialOrder existingPO : partialOrders) {
                if (existingPO.getPSt().getId() == precedingNodeId && 
                    existingPO.getSSt().getId() == succeedingNodeId) {
                    System.out.println("偏序关系已存在: " + precedingNodeId + " → " + succeedingNodeId);
                    return;
                }
            }
            
            PartialOrder po = new PartialOrder(PSt, SSt);
            partialOrders.add(po);
            System.out.println("成功添加偏序关系: " + precedingNodeId + " → " + succeedingNodeId);
        } else {
            System.err.println("错误: 无法添加偏序关系，节点不存在 - PSt: " + 
                             precedingNodeId + " (存在:" + (PSt != null) + 
                             "), SSt: " + succeedingNodeId + " (存在:" + (SSt != null) + ")");
        }
    }

    /* 批量添加偏序关系 */
    public void addPartialOrders(List<PartialOrder> pos) {
        if (pos != null && !pos.isEmpty()) {
            int addedCount = 0;
            for (PartialOrder po : pos) {
                if (po.getPSt() != null && po.getSSt() != null) {
                    partialOrders.add(po);
                    addedCount++;
                }
            }
            System.out.println("成功添加了 " + addedCount + " 个偏序关系");
        }
    }

    /* 添加偏序关系（通过节点索引） */
    public void addPartialOrderByIndex(int precedingIndex, int succeedingIndex) {
        node precedingNode = apl.get(precedingIndex);
        node succeedingNode = apl.get(succeedingIndex);
        
        if (precedingNode != null && succeedingNode != null) {
            addPartialOrder(precedingNode.id, succeedingNode.id);
        } else {
            System.err.println("错误: 无法通过索引添加偏序关系，节点不存在 - " +
                             "PSt索引:" + precedingIndex + " (存在:" + (precedingNode != null) + 
                             "), SSt索引:" + succeedingIndex + " (存在:" + (succeedingNode != null) + ")");
        }
    }

    /* 清空所有偏序关系 */
    public void clearPartialOrders() {
        partialOrders.clear();
        System.out.println("已清空所有偏序关系");
    }

    /* 获取偏序关系列表 */
    public List<PartialOrder> getPartialOrders() {
        return Collections.unmodifiableList(partialOrders);
    }

    /* 获取偏序关系数量 */
    public int getPartialOrderCount() {
        return partialOrders.size();
    }

    /* 打印所有偏序关系 */
    public void printPartialOrders() {
        System.out.println("\n=== 当前偏序关系列表 ===");
        if (partialOrders.isEmpty()) {
            System.out.println("无偏序关系");
        } else {
            for (int i = 0; i < partialOrders.size(); i++) {
                PartialOrder po = partialOrders.get(i);
                System.out.printf("%2d. %d → %d\n", i + 1, 
                                po.getPSt().getId(), po.getSSt().getId());
            }
        }
        System.out.println("总计: " + partialOrders.size() + " 个偏序关系");
    }

    public boolean validatePathWithPartialOrders(String path, int start, int end) {
        if (partialOrders.isEmpty()) return true;
        
        // 先查缓存，避免重复解析
        String cacheKey = "validate_" + start + "_" + end + "_" + path;
        if (pathCache.containsKey(cacheKey)) {
            return Boolean.parseBoolean(pathCache.get(cacheKey));
        }
        
        // 解析路径节点
        List<Integer> pathNodes = parsePathNodes(path, start, end);
        boolean isValid = true;
        
        for (PartialOrder po : partialOrders) {
            int pStIndex = findNodeIndexInPath(po.getPSt(), pathNodes);
            int sStIndex = findNodeIndexInPath(po.getSSt(), pathNodes);
            
            // 如果两个节点都在路径中，但顺序不对，则验证失败
            if (pStIndex != -1 && sStIndex != -1 && pStIndex >= sStIndex) {
                System.out.println("偏序关系验证失败: " + po.getPSt().getId() + 
                                 " 应该在 " + po.getSSt().getId() + " 之前，但路径中顺序相反");
                isValid = false;
                break;
            }
        }
        
        // 缓存验证结果
        pathCache.put(cacheKey, String.valueOf(isValid));
        return isValid;
    }

    private List<Integer> parsePathNodes(String path, int start, int end) {
        List<Integer> nodes = new ArrayList<>();
        nodes.add(start);
        
        if (!path.isEmpty() && !path.equals("原地踏步")) {
            String[] pathNodes = path.split("->");
            for (String nodeStr : pathNodes) {
                try {
                    nodes.add(Integer.parseInt(nodeStr.trim()));
                } catch (NumberFormatException e) {
                    // 忽略格式错误
                }
            }
        }
        nodes.add(end);
        return nodes;
    }

    private int findNodeIndexInPath(TokenNode tokenNode, List<Integer> pathNodes) {
        long targetId = tokenNode.getId();
        for (int i = 0; i < pathNodes.size(); i++) {
            node pathNode = apl.get(pathNodes.get(i));
            if (pathNode != null && pathNode.id == targetId) {
                return i;
            }
        }
        return -1;
    }

    private boolean violatesPartialOrders(String path, int start, int end) {
        return !validatePathWithPartialOrders(path, start, end);
    }

    /* 找到最小索引，用于后续循环下界 */
    private int getMinimumIndex(ConcurrentHashMap<Integer, node> apl) {
        int minIndex = Integer.MAX_VALUE;
        for (Integer idx : apl.keySet()) {
            if (idx < minIndex) minIndex = idx;
        }
        return minIndex == Integer.MAX_VALUE ? -1 : minIndex;
    }

    /* 检查边是否阻塞（优化点2：HashSet查询，O(1)） */
    private boolean isBlocked(int i, int j) {
        if (i == j) return false;
        String key1 = i + "," + j;
        String key2 = j + "," + i;
        return blockedEdgeSet.contains(key1) || blockedEdgeSet.contains(key2);
    }

    public void setup() {
        Random rand = new Random();                          // 随机数生成器
        /* 1. 初始化距离为"无穷大"，对角线为 0，并初始化路径列表 */
        for (int i = 0; i < LEN; i++) {
            ArrayList<String> tmplist = new ArrayList<>();
            for (int j = 0; j < LEN; j++) {
                graph1[i][j] = 20000000.0;                   // 初始"无穷大"
                tmplist.add("");     
            }
            graph1[i][i] = 0.0;                              // 自己到自己为 0
            pathlist.add(tmplist);
        }

        /* 2. 基于邻接表填初始边（双向），减少嵌套循环（优化点1） */
        boolean hasValidEdge = false;
        for (int from = 0; from < LEN; from++) {
            node nd = apl.get(from);
            if (nd == null) continue; // 过滤无效节点
            // 从邻接表获取邻居，避免重复遍历
            for (int to : adjacencyList.get(from)) {
                if (to < 0 || to >= LEN) continue; // 过滤无效邻居
                // 获取边距离（从原节点的Dis列表中匹配）
                int nebIndex = nd.Neb.indexOf(to);
                if (nebIndex == -1 || nebIndex >= nd.Dis.size()) continue;
                double dis = nd.Dis.get(nebIndex);
                if (dis <= 0 || dis >= 20000000.0) continue; // 过滤无效距离
                
                graph1[from][to] = dis;
                graph1[to][from] = dis;
                pathlist.get(from).set(to, "");
                pathlist.get(to).set(from, "");
                //System.out.println("  成功添加边：" + from + "<-->" + to + "，距离 " + dis + " 米");
                hasValidEdge = true;
            }
        }

        // 验证是否有有效初始边
        if (!hasValidEdge) {
            throw new RuntimeException("初始边构建失败：无有效邻居关系，请检查JSON文件或node类定义");
        }

        /* 3. 初始化阻塞表（改用HashSet存储，优化点2） */
        deviation = new int[LEN][LEN];
        for (int i = 0; i < LEN; i++) {
            Arrays.fill(deviation[i], -1); // -1 表示无 DSt
        }

        /* 4. 收集所有现有无向边 → 打乱 → 阻塞 5% */
        List<int[]> edgeList = new ArrayList<>();
        for (int i = 0; i < LEN; i++) {
            for (int j : adjacencyList.get(i)) {
                if (j > i && graph1[i][j] < 20000000.0) { // 只存 i<j 去重
                    edgeList.add(new int[]{i, j});
                }
            }
        }
        System.out.println("实际无向边数量 = " + edgeList.size());
        int blockCount = (int) (edgeList.size() * 0.05);     // 5%
        if (blockCount == 0 && edgeList.size() > 0) blockCount = 1; // 至少 1 条
        Collections.shuffle(edgeList, rand);                 // 打乱

        // 批量添加阻塞边到HashSet
        for (int k = 0; k < blockCount; k++) {
            int i = edgeList.get(k)[0];
            int j = edgeList.get(k)[1];
            blockedEdgeSet.add(i + "," + j);
            blockedEdgeSet.add(j + "," + i);
            
            // 同步阻塞边到ERGPathMap
            node nodeI = apl.get(i);
            node nodeJ = apl.get(j);
            if (nodeI != null && nodeJ != null) {
                TokenNode tokenI = new TokenNode();
                tokenI.setId(nodeI.id);
                TokenNode tokenJ = new TokenNode();
                tokenJ.setId(nodeJ.id);
                ERGPathMap.registerBlockedEdge(tokenI, tokenJ, true);
                //System.out.println("已注册阻塞边：" + i + "->" + j + "，状态：" + ERGPathMap.isBlocked(tokenI, tokenJ));
            } else {
                System.err.println("警告：节点 " + i + " 或 " + j + " 不存在，无法同步阻塞边");
            }
            
            System.out.println("阻塞边 " + i + "->" + j);
        }

        // 拓扑统计（保持原有输出）
        int totalNodes = LEN;
        int totalEdges = edgeList.size();
        double avgDegree = (double) (totalEdges * 2) / totalNodes;
        System.out.println("\n=== Gaia论文拓扑统计 ===");
        System.out.println("节点总数：" + totalNodes);          
        System.out.println("无向边总数：" + totalEdges);        
        System.out.println("平均节点度数：" + String.format("%.2f", avgDegree));
        System.out.println("已分配DSt的阻塞边数：" + blockCount);
        System.out.println("偏序关系数量: " + partialOrders.size());
    }

    // 路径构建辅助方法
    private String buildPath(int i, int j, int k) {
        String pathIK = pathlist.get(i).get(k);
        String pathKJ = pathlist.get(k).get(j);
        
        StringBuilder newPath = new StringBuilder();
        if (pathIK.isEmpty()) {
            newPath.append(k);
        } else {
            newPath.append(pathIK).append("->").append(k);
        }
        if (!pathKJ.isEmpty()) {
            if (newPath.length() > 0) newPath.append("->");
            newPath.append(pathKJ);
        }
        return newPath.toString();
    }

    /* Floyd 核心：并行计算优化（优化点5） */
    public void compute() {
        // 初始化路径
        for (int i = 0; i < LEN; i++) {
            for (int j = 0; j < LEN; j++) {
                if (i == j) {
                    pathlist.get(i).set(j, "原地踏步");
                } else if (graph1[i][j] < 20000000.0 && !isBlocked(i, j)) {
                    pathlist.get(i).set(j, "");
                }
            }
        }

        /* 1. 并行Floyd更新（利用多核CPU，优化点5） */
        IntStream.range(0, LEN).parallel().forEach(k -> { // k循环并行
            for (int i = 0; i < LEN; i++) {
                if (i == k || graph1[i][k] >= 20000000 - 1) continue;
                for (int j = 0; j < LEN; j++) {
                    if (j == i || j == k || graph1[k][j] >= 20000000 - 1) continue;
                    
                    // 距离更新逻辑
                    if (graph1[i][j] > graph1[i][k] + graph1[k][j]) {
                        synchronized (graph1) { // 保证线程安全
                            graph1[i][j] = graph1[i][k] + graph1[k][j];
                            graph1[j][i] = graph1[i][j];
                            String newPath = buildPath(i, j, k);
                            pathlist.get(i).set(j, newPath);
                            pathlist.get(j).set(i, reversePath(newPath));
                        }
                    }
                }
            }
        });

        /* 2. double→int 距离矩阵 */
        IntStream.range(0, LEN).parallel().forEach(i -> { // 并行转换
            for (int j = 0; j < LEN; j++) {
                graph[i][j] = (int) Math.round(graph1[i][j]);
            }
        });

        /* 3. 为每条阻塞边找 DSt 并同步更新路径（批量处理） */
        IntStream.range(0, LEN).parallel().forEach(i -> { // 并行处理阻塞边
            for (int j = 0; j < LEN; j++) {
                if (i == j || !isBlocked(i, j)) continue;
                
                System.out.println("处理阻塞边 " + i + "->" + j);
                int dSt = findDStBySK(i, j, new HashSet<>());
                deviation[i][j] = dSt;
                
                if (dSt != -1) {
                    boolean iToDStConnected = graph1[i][dSt] < 20000000.0 && !isBlocked(i, dSt);
                    boolean dStToJConnected = graph1[dSt][j] < 20000000.0 && !isBlocked(dSt, j);
                    
                    if (iToDStConnected && dStToJConnected) {
                        synchronized (graph1) {
                            graph1[i][j] = graph1[i][dSt] + graph1[dSt][j];
                            graph1[j][i] = graph1[i][j];
                            
                            String pathItoDSt = pathlist.get(i).get(dSt);
                            String pathDStToJ = pathlist.get(dSt).get(j);
                            StringBuilder detourPath = new StringBuilder();
                            if (!pathItoDSt.isEmpty()) {
                                detourPath.append(pathItoDSt).append("->");
                            }
                            detourPath.append(dSt);
                            if (!pathDStToJ.isEmpty()) {
                                detourPath.append("->").append(pathDStToJ);
                            }
                            
                            pathlist.get(i).set(j, detourPath.toString());
                            pathlist.get(j).set(i, reversePath(detourPath.toString()));
                            System.out.println("阻塞边 " + i + "->" + j + " 绕行路径: " + 
                                            i + "->" + detourPath + "->" + j);
                        }
                    } else {
                        synchronized (pathlist) {
                            pathlist.get(i).set(j, "");
                            pathlist.get(j).set(i, "");
                        }
                        System.out.println("阻塞边 " + i + "->" + j + " DSt=" + dSt + " 但不连通，标记为无路径");
                    }
                } else {
                    synchronized (pathlist) {
                        pathlist.get(i).set(j, "");
                        pathlist.get(j).set(i, "");
                    }
                    System.out.println("阻塞边 " + i + "->" + j + " 无有效DSt，标记为无路径");
                }
            }
        });

        /* 4. 重新计算所有经过阻塞边的路径（缓存复用） */
        //recomputePathsThroughBlockedEdges();

        /* 5. 验证所有路径是否满足偏序关系 */
        validateAllPathsWithPartialOrders();
    }

    private void validateAllPathsWithPartialOrders() {
        if (partialOrders.isEmpty()) return;
        
        System.out.println("\n==================================================");
        System.out.println("=== 偏序关系全局验证 ===");
        System.out.println("==================================================");
        
        int violationCount = 0;
        AtomicInteger totalChecked = new AtomicInteger(0);
        
        // 并行验证路径（优化点5）
        violationCount = IntStream.range(0, LEN).parallel().map(i -> {
            int localViolation = 0;
            for (int j = 0; j < LEN; j++) {
                if (i == j) continue;
                String path = pathlist.get(i).get(j);
                if (!path.isEmpty() && !path.equals("原地踏步")) {
                    totalChecked.incrementAndGet();
                    if (violatesPartialOrders(path, i, j)) {
                        localViolation++;
                        System.out.printf("路径违反偏序关系: %d→%s→%d\n", i, path, j);
                        synchronized (pathlist) {
                            pathlist.get(i).set(j, "");
                            pathlist.get(j).set(i, "");
                        }
                    }
                }
            }
            return localViolation;
        }).sum();
        
        System.out.printf("\n偏序关系验证结果:\n");
        System.out.printf("  检查路径数: %d\n", totalChecked.get());
        System.out.printf("  违反偏序关系: %d\n", violationCount);
        System.out.printf("  偏序关系约束数: %d\n", partialOrders.size());
        System.out.println("==================================================");
    }

    private String formatDistance(double distance) {
        if (distance >= 20000000.0) {
            return "∞    "; // 对齐格式，避免错位
        }
        return String.format("%.2f", distance);
    }

    public void printDistanceMatrix() {
        System.out.println("\n==================================================");
        System.out.println("=== 距离矩阵验证（单位：米） ===");
        System.out.println("==================================================");
        
        // 打印列头（节点索引）
        System.out.print("      ");
        for (int j = 0; j < LEN; j++) {
            System.out.printf("节点%d   ", j);
        }
        System.out.println();
        
        // 打印每行数据
        for (int i = 0; i < LEN; i++) {
            System.out.printf("节点%d  ", i);
            for (int j = 0; j < LEN; j++) {
                System.out.printf("%-6s ", formatDistance(graph1[i][j]));
            }
            System.out.println();
        }
        System.out.println("==================================================");
    }

    // 重新计算路径的方法（缓存复用，优化点4）
    private void recomputePathsThroughBlockedEdges() {
        System.out.println("\n==================================================");
        System.out.println("=== 重新计算包含阻塞边的路径（考虑偏序关系） ===");
        System.out.println("==================================================");
        
        AtomicInteger recomputeCount = new AtomicInteger(0);
        AtomicInteger noPathCount = new AtomicInteger(0);
        AtomicInteger partialOrderViolationCount = new AtomicInteger(0);
        
        // 并行处理路径重计算（优化点5）
        IntStream.range(0, LEN).parallel().forEach(i -> {
            for (int j = 0; j < LEN; j++) {
                if (i == j) continue;
                String cacheKey = i + "-" + j;
                String currentPath = pathCache.getOrDefault(cacheKey, pathlist.get(i).get(j));
                
                if (currentPath.isEmpty() || currentPath.equals("原地踏步")) {
                    return;
                }
                
                boolean needsRecompute = containsBlockedEdge(i, j, currentPath) || 
                                       violatesPartialOrders(currentPath, i, j);
                
                if (needsRecompute) {
                    recomputeCount.incrementAndGet();
                    System.out.printf("\n【待处理】节点对 %d→%d\n", i, j);
                    
                    if (violatesPartialOrders(currentPath, i, j)) {
                        System.out.printf("  原路径违反偏序关系：%d→%s→%d\n", i, currentPath, j);
                        partialOrderViolationCount.incrementAndGet();
                    } else {
                        System.out.printf("  原路径含阻塞边：%d→%s→%d\n", i, currentPath, j);
                    }
                    
                    // 重新计算路径（优先查缓存）
                    String newPath = pathCache.getOrDefault("new_" + cacheKey, 
                            findAlternativePathWithPartialOrders(i, j));
                    if (!newPath.equals("【阻塞且无绕行路径】") && !newPath.equals("【违反偏序关系】")) {
                        newPath = removeDuplicateEndNode(newPath, j);
                        if (!violatesPartialOrders(newPath, i, j)) {
                            synchronized (pathlist) {
                                pathlist.get(i).set(j, newPath);
                                pathlist.get(j).set(i, reversePath(newPath));
                            }
                            pathCache.put(cacheKey, newPath); // 更新缓存
                            System.out.printf("  新路径：%d→%s→%d（已修复）\n", i, newPath, j);
                        } else {
                            noPathCount.incrementAndGet();
                            synchronized (pathlist) {
                                pathlist.get(i).set(j, "");
                                pathlist.get(j).set(i, "");
                            }
                            pathCache.put(cacheKey, ""); // 缓存无效路径
                            System.out.printf("  结果：❌ 新路径仍违反偏序关系\n");
                        }
                    } else {
                        noPathCount.incrementAndGet();
                        synchronized (pathlist) {
                            pathlist.get(i).set(j, "");
                            pathlist.get(j).set(i, "");
                        }
                        pathCache.put(cacheKey, ""); // 缓存无效路径
                        System.out.printf("  结果：❌ 无法找到满足约束的路径\n");
                    }
                }
            }
        });
        
        // 统计汇总（保持原有输出）
        System.out.printf("\n【统计结果】\n");
        System.out.printf("  需重新计算的节点对：%d 组\n", recomputeCount);
        System.out.printf("  违反偏序关系的节点对：%d 组\n", partialOrderViolationCount);
        System.out.printf("  无有效路径的节点对：%d 组\n", noPathCount);
        System.out.println("==================================================");
    }

    // 寻找替代路径（考虑偏序关系）
    private String findAlternativePathWithPartialOrders(int start, int end) {
        String cacheKey = "alt_" + start + "_" + end;
        if (pathCache.containsKey(cacheKey)) {
            return pathCache.get(cacheKey); // 缓存复用，优化点4
        }
        
        String path = findPathAvoidingBlockedEdgesAndPartialOrders(start, end, new HashSet<>());
        String result = path.equals("【无有效路径】") ? "【阻塞且无绕行路径】" : 
                       path.equals("【违反偏序关系】") ? "【违反偏序关系】" : path;
        pathCache.put(cacheKey, result); // 缓存结果
        return result;
    }

    private String findPathAvoidingBlockedEdgesAndPartialOrders(int current, int target, Set<Integer> visited) {
        if (current == target) {
            return "";
        }
        if (visited.contains(current)) {
            return "【无有效路径】";
        }
        visited.add(current);
        
        // 从邻接表获取有效邻居（优化点1）
        List<Integer> validNeighbors = new ArrayList<>();
        for (int neighbor : adjacencyList.get(current)) {
            if (!isBlocked(current, neighbor) && !visited.contains(neighbor) && !violatesPartialOrdersForStep(current, neighbor)) {
                validNeighbors.add(neighbor);
            }
        }
        
        // 尝试每个有效邻居
        for (int neighbor : validNeighbors) {
            String subPath = findPathAvoidingBlockedEdgesAndPartialOrders(neighbor, target, new HashSet<>(visited));
            if (!subPath.equals("【无有效路径】") && !subPath.equals("【违反偏序关系】")) {
                String fullPath = neighbor + (subPath.isEmpty() ? "" : "->" + subPath);
                String completePath = current + "->" + fullPath + "->" + target;
                if (!violatesPartialOrders(completePath, current, target)) {
                    return subPath.isEmpty() ? String.valueOf(neighbor) : neighbor + "->" + subPath;
                }
            }
        }
        
        return "【无有效路径】";
    }

    /**
     * 检查单步移动是否违反偏序关系
     */
    private boolean violatesPartialOrdersForStep(int from, int to) {
        if (partialOrders.isEmpty()) return false;
        
        for (PartialOrder po : partialOrders) {
            long pStId = po.getPSt().getId();
            long sStId = po.getSSt().getId();
            
            node fromNode = apl.get(from);
            node toNode = apl.get(to);
            if (fromNode != null && toNode != null && toNode.id == sStId) {
                System.out.println("  步骤 " + from + "->" + to + " 可能违反偏序关系: " + pStId + " 必须在 " + sStId + " 之前");
                return true;
            }
        }
        return false;
    }

    // 新增方法：移除路径末尾的重复目标节点
    private String removeDuplicateEndNode(String path, int target) {
        if (path.isEmpty()) {
            return path;
        }
        String[] nodes = path.split("->");
        List<String> nodeList = new ArrayList<>(Arrays.asList(nodes));
        
        // 如果路径以目标节点结尾，移除最后一个节点
        if (!nodeList.isEmpty() && nodeList.get(nodeList.size() - 1).equals(String.valueOf(target))) {
            nodeList.remove(nodeList.size() - 1);
        }
        
        // 重新构建路径
        return String.join("->", nodeList);
    }

    // 检查路径是否包含阻塞边（基于邻接表和HashSet，优化点1+2）
    private boolean containsBlockedEdge(int start, int end, String path) {
        if (path.isEmpty() || path.equals("原地踏步")) {
            return false;
        }
        
        // 解析完整路径节点序列
        List<Integer> nodeList = new ArrayList<>();
        nodeList.add(start);
        String[] nodes = path.split("->");
        for (String nodeStr : nodes) {
            try {
                nodeList.add(Integer.parseInt(nodeStr));
            } catch (NumberFormatException e) {
                return true; // 路径格式错误，视为包含问题
            }
        }
        nodeList.add(end);
        
        // 检查每段边是否阻塞（HashSet查询，O(1)）
        for (int idx = 0; idx < nodeList.size() - 1; idx++) {
            int from = nodeList.get(idx);
            int to = nodeList.get(idx + 1);
            if (from < 0 || from >= LEN || to < 0 || to >= LEN) {
                return true;
            }
            if (isBlocked(from, to)) {
                //System.out.println("  发现阻塞边: " + from + "->" + to + " 在路径中");
                return true;
            }
        }
        return false;
    }

    // 在显示前检查路径是否包含阻塞边
    private String navigate(int from, int to) {
        if (from == to) {
            return "√ 原地踏步（无需移动）";
        }
        
        // 1. 检查缓存（优化点4）
        String cacheKey = "nav_" + from + "_" + to;
        if (pathCache.containsKey(cacheKey)) {
            return pathCache.get(cacheKey);
        }
        
        // 2. 检查偏序关系约束
        String precomputedPath = pathlist.get(from).get(to);
        boolean isPartialValid = true;
        if (!precomputedPath.isEmpty() && !precomputedPath.equals("原地踏步")) {
            isPartialValid = validatePathWithPartialOrders(precomputedPath, from, to);
        }
        
        // 3. 直接阻塞且无绕行
        if (isBlocked(from, to) && deviation[from][to] == -1) {
            pathCache.put(cacheKey, "× 阻塞且无绕行路径");
            return "× 阻塞且无绕行路径";
        }
        
        // 4. 路径包含阻塞边
        if (!precomputedPath.isEmpty() && !precomputedPath.equals("原地踏步")) {
            if (containsBlockedEdge(from, to, precomputedPath)) {
                pathCache.put(cacheKey, "× 阻塞且无绕行路径（路径含阻塞边）");
                return "× 阻塞且无绕行路径（路径含阻塞边）";
            }
            String result = isPartialValid ? 
                    String.format("√ 直接路径：%d→%s→%d", from, precomputedPath, to) : 
                    "× 违反偏序关系约束";
            pathCache.put(cacheKey, result);
            return result;
        }
        
        // 5. 无预计算路径但直接连通
        if (graph1[from][to] < 20000000.0 && !isBlocked(from, to)) {
            String directPath = from + "->" + to;
            if (violatesPartialOrders(directPath, from, to)) {
                pathCache.put(cacheKey, "× 违反偏序关系约束");
                return "× 违反偏序关系约束";
            }
            String result = String.format("√ 直接路径：%d→%d", from, to);
            pathCache.put(cacheKey, result);
            return result;
        }
        
        // 6. 其他无路径情况
        pathCache.put(cacheKey, "× 阻塞且无绕行路径（无有效连通）");
        return "× 阻塞且无绕行路径（无有效连通）";
    }

    /* 路径打印：保持原有输出样式 */
    public void printPaths() {
        long startTime = System.currentTimeMillis();
        
        try {
            // 输出到文件
            String outputFile = "D:\\Gaia\\text\\floyd_results.txt";
            PrintWriter writer = new PrintWriter(new FileWriter(outputFile));
            
            writer.println("=== 路径摘要（仅显示有效路径）===");
            
            int validPaths = 0;
            
            for (int i = 0; i < LEN; i++) {
                boolean hasValidPaths = false;
                StringBuilder nodeOutput = new StringBuilder();
                
                for (int j = 0; j < LEN; j++) {
                    if (i == j) continue;
                    
                    String path = navigate(i, j);
                    if (path.startsWith("√")) {
                        if (!hasValidPaths) {
                            nodeOutput.append("\n【起点：").append(i).append("】\n");
                            hasValidPaths = true;
                        }
                        nodeOutput.append("  ").append(i).append("→").append(j)
                                .append("：").append(path).append("\n");
                        validPaths++;
                    }
                }
                
                if (hasValidPaths) {
                    writer.println(nodeOutput);
                    // 同时在控制台显示进度
                    System.out.println("已处理起点 " + i + "，找到 " + validPaths + " 条有效路径");
                }
            }
            
            writer.printf("有效路径总数: %d\n", validPaths);
            writer.close();
            
            System.out.println("完整结果已保存到: " + outputFile);
            System.out.printf("有效路径总数: %d\n", validPaths);
            
        } catch (IOException e) {
            System.err.println("文件保存失败: " + e.getMessage());
            // 如果文件保存失败，回退到控制台输出
            printPathsToConsole();
        }
        
        long endTime = System.currentTimeMillis();
        System.out.println("路径打印完成，耗时: " + (endTime - startTime) + "ms");
    }

    private void printPathsToConsole() {
        System.out.println("=== 路径摘要（仅显示有效路径）===");
        
        int validPaths = 0;
        
        for (int i = 0; i < LEN; i++) {
            boolean hasValidPaths = false;
            StringBuilder nodeOutput = new StringBuilder();
            
            for (int j = 0; j < LEN; j++) {
                if (i == j) continue;
                
                String path = navigate(i, j);
                if (path.startsWith("√")) {
                    if (!hasValidPaths) {
                        nodeOutput.append("\n【起点：").append(i).append("】\n");
                        hasValidPaths = true;
                    }
                    nodeOutput.append("  ").append(i).append("→").append(j)
                            .append("：").append(path).append("\n");
                    validPaths++;
                }
            }
            
            if (hasValidPaths) {
                System.out.println(nodeOutput);
            }
        }
        
        System.out.printf("有效路径总数: %d\n", validPaths);
    }

    private boolean validatePath(String path) {
        if (path.contains("（原地踏步）") || path.contains("【无有效路径】")) {
            return true;
        }
        
        String[] nodes = path.split("->");
        Set<String> nodeSet = new HashSet<>();
        for (String node : nodes) {
            if (!nodeSet.add(node)) {
                System.err.println("路径验证失败：重复节点 " + node + " 在路径 " + path);
                return false;
            }
        }
        return true;
    }

    /* 找DSt：SK算法剪枝（优化点3：距离阈值筛选） */
    private int findDStBySK(int i, int j, Set<Integer> usedNodes) {
        System.out.println("为阻塞边 " + i + "->" + j + " 寻找DSt，使用 " + partialOrders.size() + " 个偏序关系");
        if (usedNodes.contains(i) || usedNodes.contains(j)) {
            return -1;
        }
        
        node startNode = apl.get(i);
        node endNode = apl.get(j);
        if (startNode == null || endNode == null) {
            System.out.println("警告：节点 " + i + " 或 " + j + " 不存在");
            return -1;
        }
        
        // 1. 初始化加密起点、终点
        TokenNode E_S = new TokenNode("", "", "");
        E_S.id = (long) i;
        E_S.xEnc = EncVecTools.ckks.encrypt((double) startNode.x);
        E_S.yEnc = EncVecTools.ckks.encrypt((double) startNode.y);
        if (E_S.xEnc == null || E_S.yEnc == null) {
            throw new RuntimeException("E_S 加密失败");
        }
        TokenNode E_D = new TokenNode("", "", "");
        E_D.id = (long) j;
        E_D.xEnc = EncVecTools.ckks.encrypt((double) endNode.x);
        E_D.yEnc = EncVecTools.ckks.encrypt((double) endNode.y);
        if (E_D.xEnc == null || E_D.yEnc == null) {
            throw new RuntimeException("E_D 加密失败");
        }
        
        // 2. 收集候选节点（剪枝：距离阈值筛选，优化点3）
        List<Integer> connectedCandidates = new ArrayList<>();
        for (int k : adjacencyList.get(i)) { // 从邻接表获取i的邻居，优化点1
            if (k == i || k == j || usedNodes.contains(k) || isBlocked(i, k)) continue;
            // 筛选：i->k 距离 < 阈值，且 k->j 连通且距离 < 阈值
            if (graph1[i][k] < DIST_THRESHOLD && isDirectlyConnected(k, j) && graph1[k][j] < DIST_THRESHOLD) {
                connectedCandidates.add(k);
                System.out.println("  通过预筛选的候选DSt: " + k + "（距离：" + graph1[i][k] + "m）");
            }
        }
        if (connectedCandidates.isEmpty()) {
            System.out.println("节点 " + i + "→" + j + " 无有效候选DSt（没有符合距离阈值的中转节点）");
            return -1;
        }
        
        // 3. 将连通候选节点转换为TokenNode
        List<TokenNode> cands = new ArrayList<>();
        for (int k : connectedCandidates) {
            node candidate = apl.get(k);
            if (candidate == null) continue;
            TokenNode midToken = new TokenNode("", "", "");
            midToken.id = (long) k;
            midToken.xEnc = EncVecTools.ckks.encrypt((double) candidate.x);
            midToken.yEnc = EncVecTools.ckks.encrypt((double) candidate.y);
            if (midToken.xEnc != null && midToken.yEnc != null) {
                cands.add(midToken);
            }
        }
        if (cands.isEmpty()) {
            System.out.println("无法为候选节点创建TokenNode");
            return -1;
        }
        
        // 4. 调用SK算法获取最优DSt（候选节点已剪枝，减少调用耗时）
        System.out.println("  调用SK算法对 " + cands.size() + " 个候选节点进行排序");
        List<PartialOrder> po = Collections.emptyList();
        
        try {
            TokenNode bestDStNode = Gaia.GaiaNavigationTools.SecureSkimming(
                    E_S, E_D, cands.get(0), cands, 0, partialOrders);
            
            if (bestDStNode != null) {
                int bestDSt = (int) bestDStNode.id;
                System.out.println("  SK算法选择的最优DSt: " + bestDSt);
                
                // 验证连通性
                if (isDirectlyConnected(i, bestDSt) && isDirectlyConnected(bestDSt, j)) {
                    System.out.println("  最优DSt " + bestDSt + " 连通性验证通过");
                    return bestDSt;
                } else {
                    System.out.println("  最优DSt " + bestDSt + " 连通性验证失败，继续寻找");
                    List<TokenNode> remainingCands = new ArrayList<>(cands);
                    remainingCands.removeIf(node -> node.id == bestDStNode.id);
                    return findBestDStFromRemaining(E_S, E_D, remainingCands, po);
                }
            }
        } catch (Exception e) {
            System.out.println("调用SecureSkimming失败：" + e.getMessage());
            e.printStackTrace();
        }
        
        System.out.println("无法找到有效DSt");
        return -1;
    }
    /* 找DSt：简化版本，避免调用有问题的SecureSkimming */
// private int findDStBySK(int i, int j, Set<Integer> usedNodes) {
//     System.out.println("为阻塞边 " + i + "->" + j + " 寻找DSt，使用 " + partialOrders.size() + " 个偏序关系");
    
//     // 临时方案：使用简单的距离优先策略，避免调用SecureSkimming
//     int bestDSt = -1;
//     double minDistance = Double.MAX_VALUE;
    
//     for (int k : adjacencyList.get(i)) {
//         if (k == i || k == j || usedNodes.contains(k) || isBlocked(i, k)) continue;
        
//         // 简单的距离优先选择
//         if (graph1[i][k] < DIST_THRESHOLD && isDirectlyConnected(k, j) && graph1[k][j] < DIST_THRESHOLD) {
//             double totalDistance = graph1[i][k] + graph1[k][j];
//             if (totalDistance < minDistance) {
//                 minDistance = totalDistance;
//                 bestDSt = k;
//             }
//         }
//     }
    
//     if (bestDSt != -1) {
//         System.out.println("  选择DSt: " + bestDSt + "，总距离: " + minDistance + "m");
//     } else {
//         System.out.println("  未找到合适DSt");
//     }
    
//     return bestDSt;
// }

    // 在剩余候选节点中继续寻找DSt
    private int findBestDStFromRemaining(TokenNode E_S, TokenNode E_D, List<TokenNode> remainingCands, List<PartialOrder> po) {
        if (remainingCands.isEmpty()) {
            return -1;
        }
        
        try {
            TokenNode nextBestDStNode = Gaia.GaiaNavigationTools.SecureSkimming(
                    E_S, E_D, remainingCands.get(0), remainingCands, 0, po);
            
            if (nextBestDStNode != null) {
                int nextBestDSt = (int) nextBestDStNode.id;
                System.out.println("  次优DSt: " + nextBestDSt);
                
                // 验证连通性
                if (isDirectlyConnected((int)E_S.id, nextBestDSt) && isDirectlyConnected(nextBestDSt, (int)E_D.id)) {
                    System.out.println("  次优DSt " + nextBestDSt + " 连通性验证通过");
                    return nextBestDSt;
                } else {
                    System.out.println("  次优DSt " + nextBestDSt + " 连通性验证失败，继续寻找");
                    List<TokenNode> newRemaining = new ArrayList<>(remainingCands);
                    newRemaining.removeIf(node -> node.id == nextBestDStNode.id);
                    return findBestDStFromRemaining(E_S, E_D, newRemaining, po);
                }
            }
        } catch (Exception e) {
            System.out.println("在剩余候选节点中调用SecureSkimming失败：" + e.getMessage());
        }
        
        return -1;
    }

    // 基于邻接表判断连通性（优化点1）
    private boolean isDirectlyConnected(int from, int to) {
        if (from == to) return true;
        // 从邻接表查询，O(1)（邻接表为ArrayList，contains为O(n)，但实际邻居数量少）
        return adjacencyList.get(from).contains(to) && !isBlocked(from, to);
    }

    /* 反转路径字符串，用于双向对称更新 */
    private String reversePath(String path) {
        if (path.isEmpty() || path.equals("原地踏步")) return path;
        String[] nodes = path.split("->");
        StringBuilder rev = new StringBuilder();
        for (int i = nodes.length - 1; i >= 0; i--) {
            rev.append(nodes[i]);
            if (i > 0) rev.append("->"); // 仅在非最后一个节点后加分隔符
        }
        return rev.toString();
    }

    // 获取路径（缓存复用，优化点4）
    public String getPath(int start, int end) {
        if (start < 0 || start >= LEN || end < 0 || end >= LEN) {
            return "";
        }
        if (start == end) {
            return start + "（原地踏步）";
        }
        
        String cacheKey = "get_" + start + "_" + end;
        if (pathCache.containsKey(cacheKey)) {
            return pathCache.get(cacheKey);
        }
        
        // 递归查询路径，包含阻塞边检测和动态绕行
        String path = getPathWithDetour(start, end, new HashSet<>());
        pathCache.put(cacheKey, path); // 缓存路径
        return path;
    }

    // 递归路径查询（基于邻接表，优化点1）
    private String getPathWithDetour(int current, int target, Set<Integer> usedNodes) {
        usedNodes.add(current);
        String cacheKey = "detour_" + current + "_" + target;
        if (pathCache.containsKey(cacheKey)) {
            return pathCache.get(cacheKey); // 缓存复用
        }
        
        // 1. 处理直接连通且无阻塞的路径
        if (graph1[current][target] < 20000000.0 && !isBlocked(current, target)) {
            String directPath = pathlist.get(current).get(target);
            String result = directPath.isEmpty() ? String.valueOf(target) : directPath + "->" + target;
            pathCache.put(cacheKey, result);
            return result;
        }
        
        // 2. 处理阻塞边的绕行路径
        if (isBlocked(current, target)) {
            int dSt = findDStBySK(current, target, usedNodes);
            if (dSt == -1) {
                pathCache.put(cacheKey, "【无有效路径】");
                return "【无有效路径】";
            }
            
            String pathToDSt = getPathWithDetour(current, dSt, new HashSet<>(usedNodes));
            String pathFromDSt = getPathWithDetour(dSt, target, new HashSet<>(usedNodes));
            if (pathToDSt.isEmpty() || pathFromDSt.isEmpty() || pathToDSt.equals("【无有效路径】") || pathFromDSt.equals("【无有效路径】")) {
                pathCache.put(cacheKey, "【无有效路径】");
                return "【无有效路径】";
            }
            
            String result = pathToDSt + "->" + pathFromDSt;
            pathCache.put(cacheKey, result);
            return result;
        }
        
        // 3. 处理非阻塞的中转路径
        String originalPath = pathlist.get(current).get(target);
        if (originalPath.isEmpty() || originalPath.equals("原地踏步")) {
            pathCache.put(cacheKey, "【无有效路径】");
            return "【无有效路径】";
        }
        
        String[] segments = originalPath.split("->");
        for (String seg : segments) {
            int next = Integer.parseInt(seg);
            if (usedNodes.contains(next)) continue;
            
            String subPath = getPathWithDetour(next, target, new HashSet<>(usedNodes));
            if (!subPath.isEmpty() && !subPath.equals("【无有效路径】") && !subPath.equals("【路径循环】")) {
                String result = next + "->" + subPath;
                pathCache.put(cacheKey, result);
                return result;
            }
        }
        
        pathCache.put(cacheKey, "【无有效路径】");
        return "【无有效路径】";
    }

    /* Getter 方法群 */
    public double[][] getGraph1() { return graph1; }
    public int[][] getGraph() { return graph; }
    public boolean[][] getBlocked() { 
        // 兼容原有调用，将HashSet转换为二维数组（仅用于获取，不用于查询）
        boolean[][] blockedArr = new boolean[LEN][LEN];
        for (String key : blockedEdgeSet) {
            String[] parts = key.split(",");
            int i = Integer.parseInt(parts[0]);
            int j = Integer.parseInt(parts[1]);
            blockedArr[i][j] = true;
            blockedArr[j][i] = true;
        }
        return blockedArr; 
    }
    public int[][] getDeviation() { return deviation; }
    public ArrayList<ArrayList<String>> getPathlist() { return pathlist; }

    /* 测试入口：保持原有功能和输出样式 */
    public static void main(String[] args) throws Exception {
        ConcurrentHashMap<Long, Integer> i2i = new ConcurrentHashMap<>();
        ConcurrentHashMap<Long, Long> ii2i = new ConcurrentHashMap<>();
        ConcurrentHashMap<Long, Long> oi2i = new ConcurrentHashMap<>();
        String json = "D:\\Gaia\\src\\main\\resources\\400-2200junctions(Manhattan) (2)\\600\\600junction.json";             // 替换为你的JSON路径
        ConcurrentHashMap<Integer, node> apl =
            JsonUtil.getNodeList600(json, i2i, ii2i, oi2i);
        WriteMapInJson(i2i, ii2i, oi2i);                     // 导出索引映射

        // 1. 初始化 CKKS Context 和 KeyGenerator
        Context ckksContext = new Context(2,4,10,20);  // 实际项目中替换为正确的Context参数
        KeyGenerator keyGen = new KeyGenerator(ckksContext); // 使用相同的context
        PublicKeys publicKeys = keyGen.getPublicKeys(); // 从密钥生成器获取公钥
        SecretKey secretKey = keyGen.getSecretKey(); // 获取私钥

        // 2. 初始化 EncVecTools
        EncVecTools.init(ckksContext, publicKeys);

        // 保存/加载密钥（首次运行保存，后续可注释保存步骤）
        try {
            EncVecTools.ckks.saveSecretKey("D:\\Gaia\\src\\main\\resources");
            EncVecTools.ckks.savePublicKeys("D:\\Gaia\\src\\main\\resources");
            System.out.println("密钥保存成功");
        } catch (IOException e) {
            System.err.println("密钥保存失败：" + e.getMessage());
            e.printStackTrace();
        }
        EncVecTools.ckks.loadSecretKey("D:\\Gaia\\src\\main\\resources");

        // 3. 初始化 GaiaNavigationTools 外部类
        CT ctInstance = new CT(publicKeys, ckksContext); // 初始化CT实例
        GaiaNavigationTools.setCKKS(EncVecTools.ckks, ctInstance);

        // 4. 初始化 Navigator 内部类的 ckks
        GaiaNavigationTools.Navigator.setCKKS(EncVecTools.ckks, ctInstance);

        // 执行Floyd算法
        Floyd_Warshall fw = new Floyd_Warshall(apl, i2i);
        System.out.println("\n=== 配置偏序关系 ===");
    
        // 示例：添加具体的偏序关系
        fw.addPartialOrder(121744327, 121744338); 
        //fw.addPartialOrder(0, 2); 
        //fw.addPartialOrder(3, 1); 
        // 打印配置的偏序关系
        fw.printPartialOrders();
        
        fw.setup(); // 初始化 & 随机阻塞
        fw.compute(); // Floyd计算 + 找DSt
        
        // 在结果中显示偏序关系的影响
        // System.out.println("\n=== 偏序关系对导航的影响 ===");
        // for (PartialOrder po : fw.getPartialOrders()) {
        //     System.out.println("偏序约束: " + po.getPSt().getId() + " 必须在 " + 
        //                     po.getSSt().getId() + " 之前访问");
        // }

        // 打印距离矩阵验证
        // double[][] graph1 = fw.getGraph1();
        // int LEN = fw.LEN;
        // System.out.println("\n=== 距离矩阵验证 ===");
        // for (int i = 0; i < LEN; i++) {
        //     for (int j = 0; j < LEN; j++) {
        //         if (graph1[i][j] < 20000000.0) {
        //             System.out.printf("graph1[%d][%d] = %.2f  ", i, j, graph1[i][j]);
        //         } else {
        //             System.out.print("∞  ");
        //         }
        //     }
        //     System.out.println();
        // }

        // 调用修复后的路径打印方法（核心修改点）
        fw.printPaths();

        // 打印全局DSt统计结果
        System.out.println("\n==================================================");
        System.out.println("=== 全局DSt统计结果（适配Gaia论文需求） ===");
        System.out.println("==================================================");
        int[][] dev = fw.getDeviation();
        int dstCount = 0;
        for (int i = 0; i < dev.length; i++) {
            for (int j = 0; j < dev[i].length; j++) {
                if (dev[i][j] != -1) {
                    dstCount++;
                    System.out.printf("DSt[%d][%d] = %d（阻塞边 %d→%d 的绕行节点）\n", 
                        i, j, dev[i][j], i, j);
                }
            }
        }
        System.out.printf("\n【统计】已分配DSt的阻塞边数：%d 条\n", dstCount);
        System.out.println("==================================================");
    }
}