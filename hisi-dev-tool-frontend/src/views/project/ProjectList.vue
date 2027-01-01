<template>
  <div class="project-list">
    <!-- Project Directory Configuration -->
    <ProjectDirConfig />

    <!-- Guidance Prompts -->
    <el-alert
      v-if="!appStore.projectDirConfigured"
      title="请先配置项目目录"
      type="warning"
      show-icon
      :closable="false"
      class="guidance-alert"
    />
    <el-alert
      v-else-if="!appStore.projectSelected"
      title="请在表格中勾选一个或多个项目以开始分析"
      type="info"
      show-icon
      :closable="false"
      class="guidance-alert"
    />
    <el-alert
      v-else
      :title="`已选择 ${appStore.selectedProjects.length} 个项目: ${appStore.selectedProjectNames.join(', ')}`"
      type="success"
      show-icon
      :closable="false"
      class="guidance-alert"
    />
    <!-- 已选项目不在本地仓库清单里：说清楚它在哪，这一页的「确认选择 (0)」才不会让人以为选丢了（最终轮 #18） -->
    <p v-if="scopeHint === 'remote-tab'" class="scope-hint" data-testid="selected-in-remote-tab">
      其中 {{ remoteOnlySelected.length }} 个在「远端项目」页签里（已克隆的远端项目），这一页的「确认选择」只管本地仓库。
      <el-button link type="primary" data-testid="goto-remote-tab" @click="activeTab = 'remote'">去远端项目页签</el-button>
    </p>
    <p v-else-if="scopeHint === 'not-in-list'" class="scope-hint" data-testid="selected-not-in-list">
      其中 {{ remoteOnlySelected.length }} 个不在当前的仓库清单里（项目目录配置变了，或仓库被移走了）。它们仍按原来的路径参与分析；要换项目，请在顶栏的「在看项目」里重新选择。
    </p>

    <el-card>
      <el-tabs v-model="activeTab" @tab-change="handleTabChange">
        <!-- ========== 本地项目 Tab ========== -->
        <el-tab-pane label="本地项目" name="local">
          <div class="card-header tab-header">
            <span>分析项目</span>
            <div class="header-buttons">
              <el-button
                v-write
                type="info"
                @click="showGroupDialog = true"
              >
                <el-icon><FolderAdd /></el-icon>
                项目分组
              </el-button>
              <el-button
                v-write
                type="warning"
                @click="handleUpdateAll"
                :loading="updatingAll"
                :disabled="!appStore.projectDirConfigured"
              >
                <el-icon><Refresh /></el-icon>
                一键更新所有仓库
              </el-button>
              <el-button
                type="success"
                @click="handleScan"
                :loading="scanning"
                :disabled="!appStore.projectDirConfigured"
              >
                <el-icon><FolderOpened /></el-icon>
                扫描仓库
              </el-button>
              <el-button v-write @click="openKgExcludeDialog">
                <el-icon><Setting /></el-icon>
                图谱屏蔽目录
              </el-button>
              <el-button v-write @click="openGlossaryDialog">
                <el-icon><EditPen /></el-icon>
                术语配置
              </el-button>
              <el-button v-write type="primary" @click="showCloneDialog = true">
                <el-icon><Plus /></el-icon>
                克隆项目
              </el-button>
              <el-button
                type="primary"
                @click="handleConfirmMultiSelect"
                :disabled="selectedProjects.length === 0"
              >
                <el-icon><Select /></el-icon>
                确认选择 ({{ selectedProjects.length }})
              </el-button>
              <el-button
                v-write
                type="success"
                @click="handleBatchGenerateKG"
                :disabled="selectedProjects.length === 0"
                :loading="batchGeneratingKG"
              >
                <el-icon><DataAnalysis /></el-icon>
                批量生成图谱 ({{ selectedProjects.length }})
              </el-button>
            </div>
          </div>
          <el-collapse v-model="expandedGroups" v-loading="loading">
            <el-collapse-item
              v-for="gp in groupedProjects"
              :key="gp.group?.appId || 'ungrouped'"
              :name="gp.group?.appId || 'ungrouped'"
            >
              <template #title>
                <div class="group-header" @click.stop>
                  <el-checkbox
                    :model-value="groupSelectionState.get(gp.group?.appId || 'ungrouped') || false"
                    @change="toggleGroupSelection(gp.group?.appId || 'ungrouped', gp.projects)"
                    @click.stop
                  />
                  <span class="group-name">{{ gp.group?.appName || '未分组' }}</span>
                  <el-tag size="small" type="info">{{ gp.projects.length }} 个项目</el-tag>
                  <el-tag v-if="gp.group?.appId" size="small">{{ gp.group.appId }}</el-tag>
                </div>
              </template>
              <el-table
                ref="groupTables"
                :data="gp.projects"
                stripe
                @selection-change="(selection: GitRepositoryInfo[]) => handleGroupSelectionChange(gp.group?.appId || 'ungrouped', selection)"
              >
                <el-table-column type="selection" width="55" />
                <el-table-column prop="name" label="项目名称">
                  <template #default="{ row }">
                    <div class="project-name-cell">
                      <span>{{ row.name }}</span>
                      <el-tag v-if="appStore.selectedProjectNames.includes(row.name)" type="success" size="small">
                        已选择
                      </el-tag>
                    </div>
                  </template>
                </el-table-column>
                <el-table-column prop="branch" label="分支" width="100" />
                <el-table-column prop="remoteUrl" label="远程地址" show-overflow-tooltip>
                  <template #default="{ row }">
                    {{ row.remoteUrl || row.url || '-' }}
                  </template>
                </el-table-column>
                <el-table-column label="状态" width="120">
                  <template #default="{ row }">
                    <el-tag :type="getStatusType(row)">{{ getStatusText(row) }}</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="来源" width="80" align="center">
                  <template #default="{ row }">
                    <el-tag :type="row.source === 'scanned' ? 'primary' : 'info'" size="small">
                      {{ row.source === 'scanned' ? '扫描' : '克隆' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="图谱状态" width="120" align="center">
                  <template #default="{ row }">
                    <div class="status-indicator">
                      <span
                        class="status-dot"
                        :class="getKnowledgeGraphStatusClass(getProjectKnowledgeGraphStatus(row.path))"
                        :title="getKnowledgeGraphStatusTooltip(row.path)"
                      ></span>
                      <span class="status-text">{{ getKnowledgeGraphStatusText(getProjectKnowledgeGraphStatus(row.path), row.path) }}</span>
                    </div>
                  </template>
                </el-table-column>
                <el-table-column label="向量状态" width="120" align="center">
                  <template #default="{ row }">
                    <div class="vector-status">
                      <div class="status-indicator">
                        <span
                          class="status-dot"
                          :class="getVectorStatusClass(getProjectVectorStatus(row.path))"
                          :title="getVectorStatusTooltip(row.path)"
                        ></span>
                        <span class="status-text">{{ getVectorStatusText(getProjectVectorStatus(row.path)) }}</span>
                      </div>
                      <span v-if="getProjectVectorProgress(row.path)" class="progress-text">
                        {{ getProjectVectorProgress(row.path)!.processed }}/{{ getProjectVectorProgress(row.path)!.total }}
                      </span>
                    </div>
                  </template>
                </el-table-column>
                <el-table-column prop="lastCommitMessage" label="最近提交" show-overflow-tooltip>
                  <template #default="{ row }">
                    <span v-if="row.lastCommitMessage">{{ row.lastCommitMessage }}</span>
                    <span v-else class="text-muted">-</span>
                  </template>
                </el-table-column>
                <el-table-column label="操作" width="450">
                  <template #default="{ row }">
                    <el-button
                      type="primary"
                      link
                      @click="handleSelect(row)"
                      :disabled="!appStore.projectDirConfigured"
                    >
                      <el-icon><Select /></el-icon>
                      选择
                    </el-button>
                    <el-button
                      v-write
                      type="info"
                      link
                      @click="showCommitDialog(row)"
                      :disabled="!appStore.projectDirConfigured"
                    >
                      <el-icon><Document /></el-icon>
                      提交分析
                    </el-button>
                    <el-button
                      v-write
                      type="success"
                      link
                      @click="handleGenerateKnowledgeGraph(row)"
                      :loading="generatingKnowledgeGraph.has(row.path)"
                      :disabled="isKnowledgeGraphButtonDisabled(row.path)"
                    >
                      <el-icon><DataAnalysis /></el-icon>
                      生成图谱
                    </el-button>
                    <el-button
                      v-write
                      type="primary"
                      link
                      @click="handleGenerateVector(row)"
                      :loading="isVectorGenerating(row.path)"
                      :disabled="isVectorButtonDisabled(row.path)"
                    >
                      <el-icon><Collection /></el-icon>
                      描述&amp;向量
                    </el-button>
                    <el-button
                      v-write
                      type="warning"
                      link
                      @click="handleArchitectureAnalysis(row)"
                      :loading="analyzingArchitecture.has(normalizePath(row.path))"
                      :disabled="!appStore.projectDirConfigured"
                    >
                      架构现状
                    </el-button>
                    <!-- 组件有多个根节点（下拉 + 两个弹窗），v-write 落不到元素上会被忽略，只能按角色整块不渲染 -->
                    <GitOperations
                      v-if="hasGit(row) && appStore.projectDirConfigured && authStore.isAdmin"
                      :project-path="getProjectPath(row.name)"
                    />
                    <el-button v-write type="info" link @click="handleRefreshProject(row)" :disabled="!appStore.projectDirConfigured">
                      <el-icon><Refresh /></el-icon>
                      图谱刷新
                    </el-button>
                    <el-button
                      v-write
                      v-if="knowledgeGraphTaskStatusMap[scopeOf(row.path)]?.status === 'PENDING'"
                      type="danger"
                      link
                      @click="handleCancelQueuedKg(row)"
                    >
                      取消排队
                    </el-button>
                  </template>
                </el-table-column>
              </el-table>
            </el-collapse-item>
          </el-collapse>
        </el-tab-pane>

        <!-- ========== 远端项目 Tab ========== -->
        <el-tab-pane label="远端项目" name="remote">
          <div class="card-header tab-header">
            <span>远端项目管理</span>
            <div class="header-buttons">
              <el-button v-write type="info" @click="showGroupDialog = true">
                <el-icon><FolderAdd /></el-icon>
                项目分组
              </el-button>
              <el-button v-write type="primary" @click="handleAddRemote">
                <el-icon><Plus /></el-icon>
                添加远端项目
              </el-button>
              <el-button @click="loadRemoteProjects">
                <el-icon><Refresh /></el-icon>
                刷新列表
              </el-button>
              <el-button
                type="primary"
                @click="handleRemoteConfirmMultiSelect"
                :disabled="selectedRemoteProjects.length === 0"
              >
                <el-icon><Select /></el-icon>
                选择 ({{ selectedRemoteProjects.filter(p => p.cloneStatus === 'CLONED').length }})
              </el-button>
              <!-- 公共功能按钮 -->
              <el-button v-write @click="openKgExcludeDialog">
                <el-icon><Setting /></el-icon>
                图谱屏蔽目录
              </el-button>
              <el-button v-write @click="openGlossaryDialogForRemote">
                <el-icon><EditPen /></el-icon>
                术语配置
              </el-button>
              <el-button
                v-write
                type="success"
                @click="handleBatchGenerateKGRemote"
                :disabled="selectedRemoteClonedProjects.length === 0"
                :loading="batchGeneratingKG"
              >
                <el-icon><DataAnalysis /></el-icon>
                批量生成图谱 ({{ selectedRemoteClonedProjects.length }})
              </el-button>
            </div>
          </div>
          <el-collapse v-model="expandedRemoteGroups" v-loading="remoteLoading">
            <el-collapse-item
              v-for="grp in groupedRemoteProjects"
              :key="grp.group?.appId || 'ungrouped'"
              :name="grp.group?.appId || 'ungrouped'"
            >
              <template #title>
                <div class="group-header" @click.stop>
                  <el-checkbox
                    :model-value="remoteGroupSelectionState.get(grp.group?.appId || 'ungrouped') || false"
                    @change="toggleRemoteGroupSelection(grp.group?.appId || 'ungrouped', grp.projects)"
                    @click.stop
                  />
                  <span class="group-name">{{ grp.group?.appName || '未分组' }}</span>
                  <el-tag size="small" type="info">{{ grp.projects.length }} 个项目</el-tag>
                  <el-tag v-if="grp.group?.appId" size="small">{{ grp.group.appId }}</el-tag>
                </div>
              </template>
              <el-table
                ref="remoteGroupTables"
                :data="grp.projects"
                stripe
                @selection-change="(selection: RemoteProject[]) => handleRemoteGroupSelectionChange(grp.group?.appId || 'ungrouped', selection)"
              >
                <el-table-column type="selection" width="55" />
                <el-table-column prop="name" label="项目名称" min-width="120">
                  <template #default="{ row }">
                    <div class="project-name-cell">
                      <span>{{ row.name }}</span>
                      <el-tag v-if="row.cloneStatus === 'CLONED' && appStore.selectedProjectNames.includes(row.name)" type="success" size="small">
                        已选择
                      </el-tag>
                    </div>
                  </template>
                </el-table-column>
                <el-table-column prop="gitUrl" label="Git地址" min-width="200" show-overflow-tooltip />
                <el-table-column prop="branch" label="分支" width="100" />
                <el-table-column label="克隆状态" width="110" align="center">
                  <template #default="{ row }">
                    <el-tooltip
                      v-if="row.cloneStatus === 'FAILED' && row.cloneError"
                      :content="row.cloneError"
                      placement="top"
                    >
                      <el-tag type="danger" size="small" style="cursor: help;">
                        {{ remoteCloneStatusText(row.cloneStatus) }}
                      </el-tag>
                    </el-tooltip>
                    <el-tag v-else :type="remoteCloneStatusType(row.cloneStatus)" size="small">
                      {{ remoteCloneStatusText(row.cloneStatus) }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="最后同步" width="170">
                  <template #default="{ row }">
                    {{ row.lastSyncAt ? formatTimestamp(row.lastSyncAt) : '-' }}
                  </template>
                </el-table-column>
                <el-table-column label="图谱状态" width="120" align="center">
                  <template #default="{ row }">
                    <template v-if="row.cloneStatus === 'CLONED'">
                      <div class="status-indicator">
                        <span
                          class="status-dot"
                          :class="getKnowledgeGraphStatusClass(getProjectKnowledgeGraphStatus(row.fullPath || row.localPath))"
                          :title="getKnowledgeGraphStatusTooltip(row.fullPath || row.localPath)"
                        ></span>
                        <span class="status-text">{{ getKnowledgeGraphStatusText(getProjectKnowledgeGraphStatus(row.fullPath || row.localPath), row.fullPath || row.localPath) }}</span>
                      </div>
                    </template>
                    <span v-else class="text-muted">-</span>
                  </template>
                </el-table-column>
                <el-table-column label="向量状态" width="120" align="center">
                  <template #default="{ row }">
                    <template v-if="row.cloneStatus === 'CLONED'">
                      <div class="vector-status">
                        <div class="status-indicator">
                          <span
                            class="status-dot"
                            :class="getVectorStatusClass(getProjectVectorStatus(row.fullPath || row.localPath))"
                            :title="getVectorStatusTooltip(row.fullPath || row.localPath)"
                          ></span>
                          <span class="status-text">{{ getVectorStatusText(getProjectVectorStatus(row.fullPath || row.localPath)) }}</span>
                        </div>
                        <span v-if="getProjectVectorProgress(row.fullPath || row.localPath)" class="progress-text">
                          {{ getProjectVectorProgress(row.fullPath || row.localPath)!.processed }}/{{ getProjectVectorProgress(row.fullPath || row.localPath)!.total }}
                        </span>
                      </div>
                    </template>
                    <span v-else class="text-muted">-</span>
                  </template>
                </el-table-column>
                <!-- 远端项目的操作列全是写操作（编辑/克隆/拉取/建图/删除…），成员不出这一列 -->
                <el-table-column v-if="authStore.isAdmin" label="操作" width="420">
                  <template #default="{ row }">
                    <el-button type="primary" link @click="handleEditRemote(row)">编辑</el-button>
                    <el-button
                      v-if="row.cloneStatus !== 'CLONED'"
                      type="success"
                      link
                      @click="handleCloneRemote(row)"
                      :disabled="row.cloneStatus === 'CLONING'"
                    >
                      克隆
                    </el-button>
                    <el-button
                      v-else
                      type="success"
                      link
                      @click="handlePullRemote(row)"
                    >
                      拉取
                    </el-button>
                    <el-button
                      type="info"
                      link
                      @click="showCommitDialogForRemote(row)"
                      :disabled="row.cloneStatus !== 'CLONED'"
                    >
                      <el-icon><Document /></el-icon>
                      提交分析
                    </el-button>
                    <GitOperations
                      v-if="row.cloneStatus === 'CLONED'"
                      :project-path="row.fullPath || row.localPath"
                    />
                    <el-button
                      type="info"
                      link
                      @click="handleRefreshProjectRemote(row)"
                      :disabled="row.cloneStatus !== 'CLONED'"
                    >
                      <el-icon><Refresh /></el-icon>
                      图谱刷新
                    </el-button>
                    <el-button
                      type="success"
                      link
                      @click="handleRemoteGenerateKg(row)"
                      :disabled="row.cloneStatus !== 'CLONED'"
                    >
                      <el-icon><DataAnalysis /></el-icon>
                      生成图谱
                    </el-button>
                    <el-button
                      type="primary"
                      link
                      @click="handleRemoteGenerateVector(row)"
                      :disabled="row.cloneStatus !== 'CLONED'"
                    >
                      <el-icon><Collection /></el-icon>
                      描述&amp;向量
                    </el-button>
                    <el-button
                      type="warning"
                      link
                      @click="handleRemoteArchitectureAnalysis(row)"
                      :disabled="row.cloneStatus !== 'CLONED'"
                    >
                      架构现状
                    </el-button>
                    <el-button type="info" link @click="openScheduleDialog(row)">定时任务配置</el-button>
                    <el-button type="danger" link @click="handleDeleteRemote(row)">删除</el-button>
                  </template>
                </el-table-column>
              </el-table>
            </el-collapse-item>
          </el-collapse>
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <!-- Clone Dialog -->
    <el-dialog v-model="showCloneDialog" title="克隆项目" width="500px">
      <el-form :model="cloneForm" label-width="100px">
        <el-form-item label="仓库地址">
          <el-input v-model="cloneForm.url" placeholder="Git仓库URL" />
        </el-form-item>
        <el-form-item label="分支">
          <el-input v-model="cloneForm.branch" placeholder="默认: master" />
        </el-form-item>
        <el-form-item label="目录名">
          <el-input v-model="cloneForm.directory" placeholder="可选，默认使用仓库名" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="showCloneDialog = false">取消</el-button>
        <el-button type="primary" @click="handleClone" :loading="cloning">克隆</el-button>
      </template>
    </el-dialog>

    <!-- Commit Analysis Dialog -->
    <el-dialog v-model="commitDialogVisible" title="提交代码分析" width="800px">
      <div v-if="commitsLoading" class="loading-container">
        <el-icon class="is-loading"><Loading /></el-icon>
        <span>加载提交列表...</span>
      </div>
      <div v-else>
        <div class="commit-header">
          <span>项目: {{ selectedProjectForCommit }}</span>
          <el-button type="primary" size="small" @click="loadCommits">刷新</el-button>
        </div>
        <el-table
          :data="commits"
          @selection-change="handleCommitSelection"
          max-height="400"
          v-loading="analysisLoading"
        >
          <el-table-column type="selection" width="55" />
          <el-table-column prop="commitId" label="Commit" width="100" />
          <el-table-column prop="shortMessage" label="提交信息" show-overflow-tooltip />
          <el-table-column prop="author" label="作者" width="120" />
          <el-table-column prop="date" label="时间" width="160">
            <template #default="{ row }">
              {{ formatDate(row.date) }}
            </template>
          </el-table-column>
        </el-table>
      </div>
      <template #footer>
        <el-button @click="commitDialogVisible = false">取消</el-button>
        <el-button
          type="warning"
          @click="handleImpactAnalysis"
          :disabled="selectedCommits.length === 0"
          :loading="analysisLoading"
        >
          影响分析
        </el-button>
        <el-button
          type="primary"
          @click="handleCodeAnalysis"
          :disabled="selectedCommits.length === 0"
          :loading="analysisLoading"
        >
          提交代码分析
        </el-button>
      </template>
    </el-dialog>

    <!-- Update All Result Dialog -->
    <el-dialog v-model="updateResultVisible" title="一键更新结果" width="600px">
      <div class="update-result">
        <el-descriptions :column="3" border>
          <el-descriptions-item label="总仓库数">{{ updateResult?.totalRepos || 0 }}</el-descriptions-item>
          <el-descriptions-item label="成功">{{ updateResult?.successCount || 0 }}</el-descriptions-item>
          <el-descriptions-item label="失败">{{ updateResult?.failCount || 0 }}</el-descriptions-item>
        </el-descriptions>
        <el-table :data="updateResult?.results || []" max-height="300" class="mt-4">
          <el-table-column prop="path" label="仓库路径" show-overflow-tooltip />
          <el-table-column prop="branch" label="分支" width="100" />
          <el-table-column label="状态" width="80">
            <template #default="{ row }">
              <el-tag :type="row.success ? 'success' : 'danger'">
                {{ row.success ? '成功' : '失败' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="message" label="消息" show-overflow-tooltip />
        </el-table>
      </div>
      <template #footer>
        <el-button type="primary" @click="updateResultVisible = false">确定</el-button>
      </template>
    </el-dialog>

    <!-- Knowledge Graph Exclude Paths Dialog -->
    <el-dialog v-model="showKgExcludeDialog" title="知识图谱生成屏蔽目录配置" width="520px">
      <div class="kg-exclude-hint">
        生成知识图谱时将跳过匹配以下路径片段的目录（相对于项目根目录，支持片段匹配，例如 <code>src/test/</code> 或 <code>target</code>）。
      </div>
      <el-input
        v-model="kgExcludeNewItem"
        placeholder="输入目录片段，按回车添加，例如 src/test/"
        @keyup.enter="addKgExcludeItem"
        class="mt-4"
      >
        <template #append>
          <el-button @click="addKgExcludeItem">添加</el-button>
        </template>
      </el-input>
      <div class="kg-exclude-tags mt-4">
        <el-tag
          v-for="(item, idx) in kgExcludeDraft"
          :key="`${item}-${idx}`"
          closable
          @close="removeKgExcludeItem(idx)"
          class="kg-exclude-tag"
        >
          {{ item }}
        </el-tag>
        <span v-if="kgExcludeDraft.length === 0" class="text-muted">（当前无屏蔽目录）</span>
      </div>
      <template #footer>
        <el-button @click="resetKgExcludeDefaults">恢复默认</el-button>
        <el-button @click="showKgExcludeDialog = false">取消</el-button>
        <el-button type="primary" @click="saveKgExcludePaths">保存</el-button>
      </template>
    </el-dialog>

    <!-- 图谱生成后处理勾选弹窗 -->
    <el-dialog v-model="generateDialogVisible" :title="pendingGenerateRow ? '生成知识图谱' : '批量生成知识图谱'" width="480px">
      <div class="kg-exclude-hint">
        选择图谱生成后是否继续生成以下内容（串行执行）：
      </div>
      <el-checkbox v-model="genVector" class="mt-4" style="display:block">语义&amp;向量（生成方法自然语言描述 + 向量）</el-checkbox>
      <el-checkbox v-model="genArchitecture" class="mt-2" style="display:block">架构现状（领域划分 / DSM / 热点）</el-checkbox>
      <div class="mt-3">
        <span style="font-size: 13px; color: var(--el-text-color-regular);">构建模式：</span>
        <el-select v-model="genBuildMode" style="width: 160px">
          <el-option label="全量-复用" value="reuse" />
          <el-option label="全量-全删" value="wipe" />
        </el-select>
      </div>
      <template #footer>
        <el-button @click="generateDialogVisible = false">取消</el-button>
        <el-button type="primary" @click="pendingGenerateRow ? doGenerateKnowledgeGraph() : doBatchGenerateKG()">开始生成</el-button>
      </template>
    </el-dialog>

    <!-- Remote Project Add/Edit Dialog -->
    <el-dialog v-model="showRemoteDialog" :title="remoteIsEdit ? '编辑远端项目' : '添加远端项目'" width="500px">
      <el-form :model="remoteForm" label-width="100px">
        <el-form-item label="项目名称" required>
          <el-input v-model="remoteForm.name" placeholder="项目名称" />
        </el-form-item>
        <el-form-item label="Git地址" required>
          <el-input v-model="remoteForm.gitUrl" placeholder="https://github.com/xxx/xxx.git" />
        </el-form-item>
        <el-form-item label="认证方式" required>
          <el-select v-model="remoteForm.authType" @change="handleAuthTypeChange">
            <el-option value="PASSWORD" label="账号密码" />
            <el-option value="SSH_KEY" label="SSH密钥" />
            <el-option value="TOKEN" label="Token" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="remoteForm.authType === 'PASSWORD'" label="用户名">
          <el-input v-model="remoteForm.username" placeholder="可选，私有仓库需要" />
        </el-form-item>
        <el-form-item v-if="remoteForm.authType === 'PASSWORD'" label="密码">
          <el-input v-model="remoteForm.password" type="password" show-password placeholder="可选，私有仓库需要" />
        </el-form-item>
        <el-form-item v-if="remoteForm.authType === 'SSH_KEY'" label="私钥路径">
          <el-input v-model="remoteForm.sshKeyPath" placeholder="如 ~/.ssh/id_rsa 或 C:\Users\xxx\.ssh\id_rsa" />
        </el-form-item>
        <el-form-item v-if="remoteForm.authType === 'TOKEN'" label="Token">
          <el-input v-model="remoteForm.token" type="password" show-password placeholder="OAuth Token 或 Personal Access Token" />
        </el-form-item>
        <el-form-item label="分支">
          <el-input v-model="remoteForm.branch" placeholder="默认: main" />
        </el-form-item>
        <el-form-item label="分组">
          <el-select v-model="remoteForm.groupId" placeholder="选择分组（可选）" clearable style="width: 100%">
            <el-option v-for="g in groups" :key="g.appId" :label="g.appName || g.appId" :value="g.appId" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="showRemoteDialog = false">取消</el-button>
        <el-button type="primary" @click="handleRemoteSubmit" :loading="remoteSubmitting">
          {{ remoteIsEdit ? '保存' : '创建' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- Schedule Config Dialog -->
    <el-dialog v-model="showScheduleDialog" title="定时任务配置" width="500px">
      <el-form :model="scheduleForm" label-width="100px">
        <el-form-item label="Cron表达式" required>
          <el-input v-model="scheduleForm.cronExpression" placeholder="例如: 0 0 2 * * ? (每天凌晨2点)" />
        </el-form-item>
        <el-form-item label="构建模式">
          <el-select v-model="scheduleForm.buildMode" style="width: 100%">
            <el-option label="增量" value="INCREMENTAL" />
            <el-option label="全量-复用" value="REUSE" />
            <el-option label="全量-全删" value="WIPE" />
          </el-select>
        </el-form-item>
        <el-form-item label="拉取最新">
          <el-switch v-model="scheduleForm.gitPullEnabled" />
          <span class="schedule-hint">执行前 git pull 最新代码</span>
        </el-form-item>
        <el-form-item v-if="scheduleForm.gitPullEnabled" label="分支">
          <el-input v-model="scheduleForm.branch" placeholder="留空跟随仓库当前分支" />
        </el-form-item>
        <el-form-item v-if="scheduleForm.buildMode === 'INCREMENTAL'" label="刷新勾选">
          <el-checkbox v-model="scheduleForm.refreshDescription">语义&amp;向量</el-checkbox>
          <el-checkbox v-model="scheduleForm.refreshArchitecture">架构现状</el-checkbox>
        </el-form-item>
        <el-form-item v-if="scheduleEditId !== null" label="启用">
          <el-switch v-model="scheduleForm.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="showScheduleDialog = false">取消</el-button>
        <el-button type="primary" @click="handleScheduleSubmit" :loading="scheduleLoading">
          {{ scheduleEditId !== null ? '保存' : '创建' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- Glossary Term Management Dialog -->
    <el-dialog v-model="showGlossaryDialog" title="术语配置" width="700px" destroy-on-close>
      <div class="glossary-hint">
        配置项目术语对照表，生成语义描述时 LLM 将自动遵守术语规范。建议在生成知识图谱描述前完成配置。
      </div>
      <div class="glossary-project-select">
        <span>项目：</span>
        <el-select
          v-model="glossaryProjectPath"
          placeholder="选择项目"
          filterable
          style="width: 400px"
          @change="onGlossaryProjectChange"
        >
          <el-option
            v-for="p in projects"
            :key="p.path"
            :label="p.name"
            :value="normalizePath(p.path)"
          />
        </el-select>
        <el-button type="primary" size="small" @click="openGlossaryAdd" :disabled="!glossaryProjectPath">
          <el-icon><Plus /></el-icon>
          新增
        </el-button>
      </div>
      <el-table :data="glossaryTerms" v-loading="glossaryLoading" empty-text="暂无术语，点击「新增」添加" stripe max-height="350">
        <el-table-column prop="term" label="术语" width="140">
          <template #default="{ row }">
            <el-tag type="success" effect="plain">{{ row.term }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="" width="40" align="center">
          <template #default>→</template>
        </el-table-column>
        <el-table-column prop="synonym" label="同义词" width="140">
          <template #default="{ row }">
            <el-tag type="info" effect="plain">{{ row.synonym }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="context" label="说明" min-width="150" show-overflow-tooltip />
        <el-table-column label="操作" width="120" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openGlossaryEdit(row)">编辑</el-button>
            <el-button link type="danger" @click="handleGlossaryDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <!-- Glossary Add/Edit Sub-Dialog -->
      <el-dialog
        v-model="showGlossaryForm"
        :title="glossaryIsEdit ? '编辑术语' : '新增术语'"
        width="420px"
        append-to-body
        destroy-on-close
      >
        <el-form :model="glossaryForm" label-width="80px" @submit.prevent="handleGlossarySubmit">
          <el-form-item label="术语" required>
            <el-input v-model="glossaryForm.term" placeholder="标准术语，如：知识图谱" />
          </el-form-item>
          <el-form-item label="同义词" required>
            <el-input v-model="glossaryForm.synonym" placeholder="LLM 可能使用的同义词，如：KG" />
          </el-form-item>
          <el-form-item label="说明">
            <el-input v-model="glossaryForm.context" placeholder="可选，如适用场景说明" />
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="showGlossaryForm = false">取消</el-button>
          <el-button type="primary" @click="handleGlossarySubmit" :loading="glossarySubmitting">
            {{ glossaryIsEdit ? '保存' : '创建' }}
          </el-button>
        </template>
      </el-dialog>

      <template #footer>
        <el-button @click="showGlossaryDialog = false">关闭</el-button>
      </template>
    </el-dialog>

    <!-- Task 75: Project Group Dialog -->
    <el-dialog v-model="showGroupDialog" title="项目分组管理" width="700px" destroy-on-close>
      <el-alert type="info" :closable="false" style="margin-bottom: 16px">
        创建 appId 分组，将多个项目归到一个应用下。日志分析和需求分析时可选择 appId 自动获取分组下的所有项目路径。
      </el-alert>

      <!-- Group list -->
      <el-table :data="groups" v-loading="loadingGroups" empty-text="暂无分组，点击「新增」创建" stripe>
        <el-table-column prop="appId" label="appId" width="120">
          <template #default="{ row }">
            <el-tag type="primary" effect="plain">{{ row.appId }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="appName" label="分组名称" width="150" />
        <el-table-column prop="projectPaths" label="项目路径" min-width="200">
          <template #default="{ row }">
            <el-tag v-for="path in row.projectPaths.slice(0, 3)" :key="path" size="small" style="margin: 2px">
              {{ path.split('/').pop() }}
            </el-tag>
            <el-tag v-if="row.projectPaths.length > 3" size="small" type="info">
              +{{ row.projectPaths.length - 3 }}更多
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="description" label="描述" width="150" show-overflow-tooltip />
        <el-table-column label="操作" width="120" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openGroupEdit(row)">编辑</el-button>
            <el-button link type="danger" @click="handleGroupDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <!-- Add/Edit Group Sub-Dialog -->
      <el-dialog
        v-model="showGroupFormDialog"
        :title="editingGroup ? '编辑分组' : '新增分组'"
        width="500px"
        append-to-body
        destroy-on-close
      >
        <el-form :model="groupForm" label-width="100px">
          <el-form-item label="appId" required>
            <el-input v-model="groupForm.appId" placeholder="如: hiapm" :disabled="!!editingGroup" />
          </el-form-item>
          <el-form-item label="分组名称" required>
            <el-input v-model="groupForm.appName" placeholder="如: HiAPM 平台" />
          </el-form-item>
          <el-form-item label="项目路径" required>
            <el-select
              v-model="groupForm.projectPaths"
              multiple
              filterable
              placeholder="选择项目（本地+远端）"
              style="width: 100%"
            >
              <!-- 本地项目 -->
              <el-option-group label="本地项目">
                <el-option
                  v-for="p in projects"
                  :key="normalizePath(p.path)"
                  :label="p.name"
                  :value="normalizePath(p.path)"
                />
              </el-option-group>
              <!-- 远端项目（已克隆） -->
              <el-option-group label="远端项目">
                <el-option
                  v-for="p in remoteProjects.filter(rp => rp.cloneStatus === 'CLONED' && rp.localPath)"
                  :key="normalizePath(p.localPath)"
                  :label="p.name"
                  :value="normalizePath(p.localPath)"
                />
              </el-option-group>
            </el-select>
          </el-form-item>
          <el-form-item label="描述">
            <el-input v-model="groupForm.description" type="textarea" :rows="2" placeholder="可选" />
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="showGroupFormDialog = false">取消</el-button>
          <el-button type="primary" @click="handleGroupSave">{{ editingGroup ? '保存' : '创建' }}</el-button>
        </template>
      </el-dialog>

      <template #footer>
        <el-button type="primary" size="small" @click="openGroupAdd">
          <el-icon><Plus /></el-icon>
          新增分组
        </el-button>
        <el-button @click="showGroupDialog = false">关闭</el-button>
      </template>
    </el-dialog>

  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onUnmounted, watch, nextTick } from 'vue'
import { useRouter } from 'vue-router'
import { Plus, Select, FolderOpened, FolderAdd, Document, Refresh, Loading, DataAnalysis, Collection, Setting, EditPen } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox, type TableInstance } from 'element-plus'
import { projectApi } from '@/api/project'
import { formatEpoch } from '@/utils/formatEpoch'
import { gitApi, type GitCommit, type UpdateAllResponse } from '@/api/git'
import { knowledgeGraphApi, type KnowledgeGraphTask } from '@/api/knowledgeGraph'
import { getVectorGenerationStatusBatch, startVectorGeneration, regenerateAll, type VectorGenerationTask } from '@/api/vectorGeneration'
import { glossaryApi } from '@/api/glossary'
import type { GlossaryTerm } from '@/types/glossary'
import { listRemoteProjects, createRemoteProject, updateRemoteProject, deleteRemoteProject, cloneRemoteProject, pullRemoteProject } from '@/api/remote-project'
import { listKgSchedules, createKgSchedule, updateKgSchedule } from '@/api/kg-schedule'
import { projectGroupApi, type ProjectGroup } from '@/api/projectGroup'
import type { RemoteProject, CreateRemoteProjectRequest, UpdateRemoteProjectRequest } from '@/types/remote-project'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'
import { ramChatApi } from '@/api/ramChat'
import ProjectDirConfig from '@/components/ProjectDirConfig.vue'
import GitOperations from '@/components/GitOperations.vue'
import type { GitRepositoryInfo } from '@/types/callchain'
import { kgRunningShortText, kgRunningText } from './kgTaskPhase'
import { selectedOutsideList, selectionScopeHint } from './selectionScope'
import { scopeKeyOfPath } from '@/utils/identityCatalog'

const router = useRouter()
const appStore = useAppStore()
const authStore = useAuthStore()

// 标准化路径格式（将反斜杠转换为正斜杠，与后端保持一致）
const normalizePath = (path: string): string => {
  if (!path) return ''
  return path.trim().replace(/\\/g, '/').replace(/\/+$/, '')
}

/** v8：后端作用域键（id 模式物理路径→repoId；path 模式原样）。状态 map 一律以作用域键为 key。 */
const scopeOf = (path: string): string => scopeKeyOfPath(normalizePath(path))

// 前端防呆：记录每个项目上次点击生成的时间（内存中，刷新可重置）
const lastGenerateTimes = reactive<Record<string, number>>({})
const ONE_MINUTE_MS = 60 * 1000

// 检查项目是否在冷却时间内
const isInCooldown = (projectPath: string) => {
  const normalizedPath = normalizePath(projectPath)
  const lastTime = lastGenerateTimes[normalizedPath]
  if (!lastTime) return false
  return Date.now() - lastTime < ONE_MINUTE_MS
}

// 记录项目当前点击时间
const recordGenerateTime = (projectPath: string) => {
  const normalizedPath = normalizePath(projectPath)
  lastGenerateTimes[normalizedPath] = Date.now()
}

const loading = ref(false)
const cloning = ref(false)
const scanning = ref(false)
const updatingAll = ref(false)
const showCloneDialog = ref(false)
// Task 75: 项目分组状态
const showGroupDialog = ref(false)
const showGroupFormDialog = ref(false)
const groups = ref<ProjectGroup[]>([])
const loadingGroups = ref(false)
const editingGroup = ref<ProjectGroup | null>(null)
const expandedGroups = ref<string[]>([])

// 分组选择状态
const groupSelectionState = ref<Map<string, boolean>>(new Map())

// 每个分组的当前选中行
const groupSelections = ref<Map<string, GitRepositoryInfo[]>>(new Map())

// 切换分组全选
const toggleGroupSelection = (groupKey: string, groupProjects: GitRepositoryInfo[]) => {
  const currentState = groupSelectionState.value.get(groupKey) || false
  const newState = !currentState
  groupSelectionState.value.set(groupKey, newState)

  if (newState) {
    groupSelections.value.set(groupKey, [...groupProjects])
  } else {
    groupSelections.value.set(groupKey, [])
  }
  mergeAllGroupSelections()
}

// 合并所有分组的选择状态
const mergeAllGroupSelections = () => {
  const allSelection: GitRepositoryInfo[] = []
  groupSelections.value.forEach((selection) => {
    allSelection.push(...selection)
  })
  selectedProjects.value = allSelection
}

// 处理分组内选择变化（由 el-table 的 selection-change 事件触发）
const handleGroupSelectionChange = (groupKey: string, selection: GitRepositoryInfo[]) => {
  groupSelections.value.set(groupKey, selection)
  const group = groupedProjects.value.find(g => (g.group?.appId || 'ungrouped') === groupKey)
  if (group) {
    groupSelectionState.value.set(groupKey, selection.length === group.projects.length && group.projects.length > 0)
  }
  mergeAllGroupSelections()
}

// 未分组项目 computed
const ungroupedProjects = computed(() => {
  const assignedPaths = new Set(groups.value.flatMap(g => g.projectPaths))
  return projects.value.filter(p => !assignedPaths.has(normalizePath(p.path)))
})

// 按分组归类项目 computed
const groupedProjects = computed(() => {
  const result: { group: ProjectGroup | null; projects: GitRepositoryInfo[] }[] = []
  const assigned = new Set<string>()

  // 按分组归类
  for (const g of groups.value) {
    const matched = projects.value.filter(p => g.projectPaths.includes(normalizePath(p.path)))
    if (matched.length > 0) {
      result.push({ group: g, projects: matched })
      matched.forEach(p => assigned.add(normalizePath(p.path)))
    }
  }

  // 未分组项目
  const ungrouped = projects.value.filter(p => !assigned.has(normalizePath(p.path)))
  if (ungrouped.length > 0) {
    result.push({ group: null, projects: ungrouped })
  }

  return result
})
const groupForm = reactive({
  appId: '',
  appName: '',
  projectPaths: [] as string[],
  description: ''
})
const projects = ref<GitRepositoryInfo[]>([])

// Commit analysis state
const commitDialogVisible = ref(false)
const commitsLoading = ref(false)
const analysisLoading = ref(false)
const selectedProjectForCommit = ref('')
const commits = ref<GitCommit[]>([])
const selectedCommits = ref<GitCommit[]>([])

// Update all result
const updateResultVisible = ref(false)
const updateResult = ref<UpdateAllResponse | null>(null)

const cloneForm = reactive({
  url: '',
  branch: 'master',
  directory: ''
})

// Track knowledge graph generation
const generatingKnowledgeGraph = ref<Set<string>>(new Set())
// Track vector generation
const generatingVector = ref<Set<string>>(new Set())

// Knowledge graph exclude paths config (defaults: common build outputs + IDE/VCS + git worktrees + test directory)
// 注意：`.worktrees` 必须排除 —— git worktree 子目录是其它分支的独立 checkout，
// 不排除会导致 KG 出现幽灵入口点（当前分支不存在的 Controller/方法）。
const DEFAULT_KG_EXCLUDE_PATHS = ['target', 'build', 'node_modules', '.git', '.worktrees', '.idea', '.vscode', '.claude', '.codeai', 'out', 'bin', 'dist', 'generated-sources', 'src/test/']
const KG_EXCLUDE_STORAGE_KEY = 'hisi.kg.excludePaths'
const kgExcludePaths = ref<string[]>(
  (() => {
    try {
      const saved = localStorage.getItem(KG_EXCLUDE_STORAGE_KEY)
      if (saved) {
        const parsed = JSON.parse(saved)
        if (Array.isArray(parsed)) return parsed
      }
    } catch {
      // Ignore parse errors
    }
    return [...DEFAULT_KG_EXCLUDE_PATHS]
  })()
)
const showKgExcludeDialog = ref(false)
const kgExcludeDraft = ref<string[]>([])
const kgExcludeNewItem = ref('')

const openKgExcludeDialog = () => {
  kgExcludeDraft.value = [...kgExcludePaths.value]
  kgExcludeNewItem.value = ''
  showKgExcludeDialog.value = true
}

const addKgExcludeItem = () => {
  const item = kgExcludeNewItem.value.trim()
  if (!item) return
  if (!kgExcludeDraft.value.includes(item)) {
    kgExcludeDraft.value.push(item)
  }
  kgExcludeNewItem.value = ''
}

const removeKgExcludeItem = (index: number) => {
  kgExcludeDraft.value.splice(index, 1)
}

const resetKgExcludeDefaults = () => {
  kgExcludeDraft.value = [...DEFAULT_KG_EXCLUDE_PATHS]
}

const saveKgExcludePaths = () => {
  kgExcludePaths.value = [...kgExcludeDraft.value]
  try {
    localStorage.setItem(KG_EXCLUDE_STORAGE_KEY, JSON.stringify(kgExcludePaths.value))
  } catch (e) {
    console.error('Failed to persist KG exclude paths:', e)
  }
  showKgExcludeDialog.value = false
  ElMessage.success('已保存屏蔽目录配置')
}

// ============================================================
// Glossary Term Management
// ============================================================
const showGlossaryDialog = ref(false)
const glossaryTerms = ref<GlossaryTerm[]>([])
const glossaryLoading = ref(false)
const glossarySubmitting = ref(false)
const showGlossaryForm = ref(false)
const glossaryIsEdit = ref(false)
const glossaryEditId = ref<number | null>(null)
const glossaryForm = ref({ term: '', synonym: '', context: '' })
const glossaryProjectPath = ref('')

const openGlossaryDialog = () => {
  const selected = appStore.selectedProjects
  if (selected.length === 1) {
    glossaryProjectPath.value = normalizePath(selected[0].path)
  } else if (projects.value.length > 0 && selected.length === 0) {
    glossaryProjectPath.value = ''
  } else if (selected.length > 1) {
    glossaryProjectPath.value = normalizePath(selected[0].path)
  }
  showGlossaryDialog.value = true
  if (glossaryProjectPath.value) {
    loadGlossaryTerms()
  }
}

const loadGlossaryTerms = async () => {
  if (!glossaryProjectPath.value) return
  glossaryLoading.value = true
  try {
    glossaryTerms.value = await glossaryApi.list(glossaryProjectPath.value) as unknown as GlossaryTerm[]
  } catch {
    ElMessage.error('加载术语列表失败')
  } finally {
    glossaryLoading.value = false
  }
}

const onGlossaryProjectChange = () => {
  glossaryTerms.value = []
  if (glossaryProjectPath.value) {
    loadGlossaryTerms()
  }
}

const openGlossaryAdd = () => {
  glossaryIsEdit.value = false
  glossaryEditId.value = null
  glossaryForm.value = { term: '', synonym: '', context: '' }
  showGlossaryForm.value = true
}

const openGlossaryEdit = (term: GlossaryTerm) => {
  glossaryIsEdit.value = true
  glossaryEditId.value = term.id!
  glossaryForm.value = {
    term: term.term,
    synonym: term.synonym,
    context: term.context || ''
  }
  showGlossaryForm.value = true
}

const handleGlossarySubmit = async () => {
  if (!glossaryForm.value.term.trim() || !glossaryForm.value.synonym.trim()) {
    ElMessage.warning('术语和同义词不能为空')
    return
  }
  if (!glossaryProjectPath.value) {
    ElMessage.warning('请先选择项目')
    return
  }
  glossarySubmitting.value = true
  try {
    const payload: GlossaryTerm = {
      projectPath: glossaryProjectPath.value,
      term: glossaryForm.value.term.trim(),
      synonym: glossaryForm.value.synonym.trim(),
      context: glossaryForm.value.context.trim() || undefined
    }
    if (glossaryIsEdit.value && glossaryEditId.value != null) {
      await glossaryApi.update(glossaryEditId.value, payload)
      ElMessage.success('术语已更新')
    } else {
      await glossaryApi.create(payload)
      ElMessage.success('术语已创建')
    }
    showGlossaryForm.value = false
    await loadGlossaryTerms()
  } catch {
    ElMessage.error(glossaryIsEdit.value ? '更新失败' : '创建失败')
  } finally {
    glossarySubmitting.value = false
  }
}

const handleGlossaryDelete = async (term: GlossaryTerm) => {
  try {
    await ElMessageBox.confirm(
      `确定删除术语「${term.term}（${term.synonym}）」？`,
      '删除确认',
      { type: 'warning' }
    )
    await glossaryApi.delete(term.id!)
    ElMessage.success('已删除')
    await loadGlossaryTerms()
  } catch {
    // user cancelled
  }
}

// ============================================================
// Task 75: Project Group Management
// ============================================================

const loadGroups = async () => {
  loadingGroups.value = true
  try {
    groups.value = await projectGroupApi.getGroups()
    // 默认展开所有分组
    expandedGroups.value = groups.value.map(g => g.appId)
    // 始终包含未分组
    if (ungroupedProjects.value.length > 0) {
      expandedGroups.value.push('ungrouped')
    }
  } catch (e) {
    ElMessage.error('加载分组列表失败')
  } finally {
    loadingGroups.value = false
  }
}

const openGroupAdd = () => {
  editingGroup.value = null
  Object.assign(groupForm, {
    appId: '',
    appName: '',
    projectPaths: [],
    description: ''
  })
  showGroupFormDialog.value = true
}

const openGroupEdit = (group: ProjectGroup) => {
  editingGroup.value = group
  Object.assign(groupForm, {
    appId: group.appId,
    appName: group.appName,
    projectPaths: [...group.projectPaths],
    description: group.description || ''
  })
  showGroupFormDialog.value = true
}

const handleGroupSave = async () => {
  if (!groupForm.appId) {
    ElMessage.warning('请填写 appId')
    return
  }
  if (!groupForm.appName) {
    ElMessage.warning('请填写分组名称')
    return
  }
  if (groupForm.projectPaths.length === 0) {
    ElMessage.warning('请选择至少一个项目')
    return
  }

  // 创建模式：检查 appId 是否已存在
  if (!editingGroup.value) {
    const exists = groups.value.some(g => g.appId === groupForm.appId)
    if (exists) {
      ElMessage.warning(`appId "${groupForm.appId}" 已存在，请使用其他名称`)
      return
    }
  }

  try {
    await projectGroupApi.saveGroup({
      appId: groupForm.appId,
      appName: groupForm.appName,
      projectPaths: groupForm.projectPaths,
      description: groupForm.description
    })
    ElMessage.success(editingGroup.value ? '分组已更新' : '分组已创建')
    await loadGroups()
    showGroupFormDialog.value = false
  } catch (e) {
    ElMessage.error('保存分组失败')
  }
}

const handleGroupDelete = async (group: ProjectGroup) => {
  try {
    await ElMessageBox.confirm(
      `确定删除分组「${group.appName} (${group.appId})」？`,
      '删除确认',
      { type: 'warning' }
    )
    await projectGroupApi.deleteGroup(group.appId)
    ElMessage.success('已删除')
    await loadGroups()
  } catch {
    // user cancelled
  }
}

// Watch dialog open to load groups
watch(showGroupDialog, (val) => {
  if (val) {
    loadGroups()
  }
})

// Knowledge graph task status map
const knowledgeGraphTaskStatusMap = ref<Record<string, KnowledgeGraphTask>>({})
// Knowledge graph status map (for data stats)
const knowledgeGraphStatusMap = ref<Record<string, { status: string; methodNodeCount: number; callRelationCount: number; entryPointCount: number }>>({})
// Vector generation status map
const vectorGenerationStatusMap = ref<Record<string, VectorGenerationTask>>({})
let kgPollingTimer: ReturnType<typeof setInterval> | null = null
let vectorPollingTimer: ReturnType<typeof setInterval> | null = null
// 轮询最大时长（ms）：后端任务若卡住，前端不得无限轮询
const KG_POLLING_MAX_MS = 2 * 60 * 60 * 1000
const VECTOR_POLLING_MAX_MS = 2 * 60 * 60 * 1000
const ARCH_POLLING_MAX_MS = 60 * 60 * 1000
let kgPollingStartedAt = 0
let vectorPollingStartedAt = 0

// ============================================================
// Knowledge Graph Task Status Management
// ============================================================

// Knowledge graph status class
const getKnowledgeGraphStatusClass = (status?: string) => {
  const classes: Record<string, string> = {
    PENDING: 'status-pending',
    RUNNING: 'status-running',
    COMPLETED: 'status-completed',
    FAILED: 'status-failed',
    generated: 'status-completed',
    not_generated: 'status-none'
  }
  return classes[status || ''] || 'status-none'
}

/** 建图排队位置（后端每次查任务状态实时算）：1 = 正在执行；≥2 = 排队中。不在排队中返回 undefined。 */
const getKgQueuePosition = (projectPath?: string) => {
  if (!projectPath) return undefined
  const position = knowledgeGraphTaskStatusMap.value[scopeOf(projectPath)]?.queuePosition
  return position && position > 1 ? position : undefined
}

// Knowledge graph status tooltip
const getKnowledgeGraphStatusTooltip = (projectPath: string) => {
  const normalizedPath = scopeOf(projectPath)
  const task = knowledgeGraphTaskStatusMap.value[normalizedPath]
  const status = knowledgeGraphStatusMap.value[normalizedPath]

  if (task) {
    const queuePosition = getKgQueuePosition(projectPath)
    if (task.status === 'PENDING' && queuePosition) {
      return `排队中（第 ${queuePosition} 位）\n前面还有 ${queuePosition - 1} 个项目在生成`
    }
    const tooltips: Record<string, string> = {
      PENDING: '等待生成知识图谱',
      // 最终轮 #17：图谱主体建完后任务还在跑向量 / 架构聚合，写明当前在跑什么
      RUNNING: kgRunningText(task.currentStep),
      COMPLETED: `知识图谱已生成\n方法节点: ${task.methodNodeCount || 0}\n调用关系: ${task.callRelationCount || 0}\n入口点: ${task.entryPointCount || 0}`,
      FAILED: `生成失败: ${task.errorMessage || '未知错误'}`
    }
    return tooltips[task.status || ''] || '未生成知识图谱'
  }

  if (status && status.methodNodeCount > 0) {
    return `知识图谱已生成\n方法节点: ${status.methodNodeCount}\n调用关系: ${status.callRelationCount}\n入口点: ${status.entryPointCount}`
  }

  return '未生成知识图谱'
}

// Knowledge graph status text（projectPath 用于取排队位置：PENDING 且排在第 2 位起显示位次；
// 列宽只有 120px，紧凑写法才不折行，完整说法在悬浮提示里）
const getKnowledgeGraphStatusText = (status?: string, projectPath?: string) => {
  if (status === 'PENDING') {
    const queuePosition = getKgQueuePosition(projectPath)
    if (queuePosition) return `排队中 第${queuePosition}位`
  }
  if (status === 'RUNNING') {
    // 最终轮 #17：主体建完后的阶段在窄列里写成「向量化」「聚合中」
    return kgRunningShortText(knowledgeGraphTaskStatusMap.value[scopeOf(projectPath ?? '')]?.currentStep)
  }
  const texts: Record<string, string> = {
    PENDING: '等待中',
    RUNNING: '生成中',
    COMPLETED: '已完成',
    FAILED: '失败',
    generated: '已生成',
    not_generated: '未生成'
  }
  return texts[status || ''] || '未生成'
}

// Get knowledge graph task status for a project
const getProjectKnowledgeGraphStatus = (projectPath: string) => {
  const normalizedPath = scopeOf(projectPath)
  const task = knowledgeGraphTaskStatusMap.value[normalizedPath]
  if (task) {
    // 前端额外检查：如果任务处于RUNNING状态超过1天，视为FAILED
    if ((task.status === 'PENDING' || task.status === 'RUNNING') && task.startTime) {
      const startTime = new Date(task.startTime).getTime()
      const now = Date.now()
      const hours = (now - startTime) / (1000 * 60 * 60)
      if (hours >= 24) {
        return 'FAILED'
      }
    }
    return task.status
  }
  const status = knowledgeGraphStatusMap.value[normalizedPath]
  if (status && status.methodNodeCount > 0) {
    return 'generated'
  }
  return 'not_generated'
}

// Check if knowledge graph button should be disabled
const isKnowledgeGraphButtonDisabled = (projectPath: string) => {
  if (!appStore.projectDirConfigured) return true
  if (generatingKnowledgeGraph.value.has(normalizePath(projectPath))) return true
  // 只有冷却时间内才禁用，刷新页面或超过60秒后可以重新触发
  return isInCooldown(projectPath)
}

// ============================================================
// Vector Generation Task Status Management
// ============================================================

// Vector generation status class
const getVectorStatusClass = (status?: string) => {
  const classes: Record<string, string> = {
    PENDING: 'status-pending',
    RUNNING: 'status-running',
    COMPLETED: 'status-completed',
    FAILED: 'status-failed'
  }
  return classes[status || ''] || 'status-none'
}

// Vector generation status text
const getVectorStatusText = (status?: string) => {
  const texts: Record<string, string> = {
    PENDING: '等待中',
    RUNNING: '生成中',
    COMPLETED: '已完成',
    // 2026-12-29 远端复核问题 4（P1）：失败原因在圆点悬停提示里（errorMessage 已透出），
    // 文本上给个显眼提示，别让「失败」看起来像数据坏了却无处可查
    FAILED: '失败（悬停看原因）'
  }
  return texts[status || ''] || '未生成'
}

// Vector generation status tooltip
const getVectorStatusTooltip = (projectPath: string) => {
  const normalizedPath = scopeOf(projectPath)
  const task = vectorGenerationStatusMap.value[normalizedPath]
  if (task) {
    const tooltips: Record<string, string> = {
      PENDING: '等待生成向量',
      RUNNING: `正在生成向量...\n进度: ${task.processedMethods}/${task.totalMethods}`,
      COMPLETED: `向量已生成\n处理方法数: ${task.totalMethods}\n耗时: ${task.costTimeMs ? (task.costTimeMs / 1000).toFixed(1) + 's' : '-'}`,
      FAILED: `生成失败: ${task.errorMessage || '未知错误'}`
    }
    return tooltips[task.status || ''] || '未生成向量'
  }
  return '未生成向量'
}

// Get vector generation task status for a project
const getProjectVectorStatus = (projectPath: string) => {
  const normalizedPath = scopeOf(projectPath)
  const task = vectorGenerationStatusMap.value[normalizedPath]
  if (!task) return undefined

  // 前端额外检查：如果任务处于RUNNING状态超过1天，视为FAILED
  if ((task.status === 'PENDING' || task.status === 'RUNNING') && task.startTime) {
    const startTime = new Date(task.startTime).getTime()
    const now = Date.now()
    const hours = (now - startTime) / (1000 * 60 * 60)
    if (hours >= 24) {
      return 'FAILED'
    }
  }
  return task.status
}

// Get vector generation progress for a project
const getProjectVectorProgress = (projectPath: string) => {
  const normalizedPath = scopeOf(projectPath)
  const task = vectorGenerationStatusMap.value[normalizedPath]
  if (task && (task.status === 'RUNNING' || task.status === 'COMPLETED')) {
    return {
      processed: task.processedMethods,
      total: task.totalMethods
    }
  }
  return null
}

// Check if vector generation button should be disabled
const isVectorButtonDisabled = (projectPath: string) => {
  if (!appStore.projectDirConfigured) return true
  if (generatingVector.value.has(normalizePath(projectPath))) return true
  // 只有冷却时间内才禁用，刷新页面或超过60秒后可以重新触发
  return isInCooldown(projectPath)
}

// Check if vector generation button is loading
const isVectorGenerating = (projectPath: string) => {
  return generatingVector.value.has(normalizePath(projectPath))
}

// Start polling for vector generation tasks
const startVectorPolling = () => {
  if (vectorPollingTimer) {
    return
  }
  vectorPollingStartedAt = Date.now()
  vectorPollingTimer = setInterval(async () => {
    if (Date.now() - vectorPollingStartedAt > VECTOR_POLLING_MAX_MS) {
      stopVectorPolling()
      ElMessage.warning('向量生成时间过长，已停止自动刷新，请手动刷新查看状态')
      return
    }
    const runningTasks = Object.values(vectorGenerationStatusMap.value)
      .filter(t => t.status === 'PENDING' || t.status === 'RUNNING')

    if (runningTasks.length === 0) {
      stopVectorPolling()
      return
    }

    const runningProjectPaths = runningTasks.map(t => t.projectPath)

    try {
      const tasks = await getVectorGenerationStatusBatch(runningProjectPaths)
      if (tasks && Array.isArray(tasks)) {
        const newMap = { ...vectorGenerationStatusMap.value }
        tasks.forEach(task => {
          if (task) {
            newMap[scopeOf(task.projectPath)] = task
          }
        })
        vectorGenerationStatusMap.value = newMap

        const stillRunning = tasks.some(t => t && (t.status === 'PENDING' || t.status === 'RUNNING'))
        if (!stillRunning) {
          stopVectorPolling()
        }
      }
    } catch (e) {
      console.error('Failed to poll vector generation task status:', e)
    }
  }, 5000) // Poll every 5 seconds for faster updates
}

// Stop vector generation polling
const stopVectorPolling = () => {
  if (vectorPollingTimer) {
    clearInterval(vectorPollingTimer)
    vectorPollingTimer = null
  }
}

// Load all vector generation statuses
const loadAllVectorGenerationStatuses = async () => {
  if (projects.value.length === 0) return

  const projectPaths = projects.value.map(p => scopeOf(p.path))

  try {
    const tasks = await getVectorGenerationStatusBatch(projectPaths)
    if (tasks && Array.isArray(tasks)) {
      const newTaskMap: Record<string, VectorGenerationTask> = {}
      let hasRunning = false
      tasks.forEach(task => {
        if (task) {
          newTaskMap[scopeOf(task.projectPath)] = task
          if (task.status === 'PENDING' || task.status === 'RUNNING') {
            hasRunning = true
          }
        }
      })
      vectorGenerationStatusMap.value = newTaskMap
      if (hasRunning) {
        startVectorPolling()
      }
    }
  } catch (e) {
    console.error('Failed to load vector generation statuses:', e)
  }
}

// Start polling for knowledge graph tasks
const startKgPolling = () => {
  if (kgPollingTimer) {
    return
  }
  kgPollingStartedAt = Date.now()
  kgPollingTimer = setInterval(async () => {
    if (Date.now() - kgPollingStartedAt > KG_POLLING_MAX_MS) {
      stopKgPolling()
      ElMessage.warning('知识图谱生成时间过长，已停止自动刷新，请手动刷新查看状态')
      return
    }
    const runningTasks = Object.values(knowledgeGraphTaskStatusMap.value)
      .filter(t => t.status === 'PENDING' || t.status === 'RUNNING')

    if (runningTasks.length === 0) {
      stopKgPolling()
      return
    }

    const runningProjectPaths = runningTasks.map(t => t.projectPath)

    try {
      const tasks = await knowledgeGraphApi.getTaskStatus(runningProjectPaths)
      if (tasks && Array.isArray(tasks)) {
        const newMap = { ...knowledgeGraphTaskStatusMap.value }
        tasks.forEach(task => {
          newMap[scopeOf(task.projectPath)] = task
        })
        knowledgeGraphTaskStatusMap.value = newMap

        const stillRunning = tasks.some(t => t.status === 'PENDING' || t.status === 'RUNNING')
        if (!stillRunning) {
          stopKgPolling()
          // Reload knowledge graph statuses for completed tasks
          loadAllKnowledgeGraphStatuses()
        }
      }
    } catch (e) {
      console.error('Failed to poll knowledge graph task status:', e)
    }
  }, 20000)
}

// Stop knowledge graph polling
const stopKgPolling = () => {
  if (kgPollingTimer) {
    clearInterval(kgPollingTimer)
    kgPollingTimer = null
  }
}

// Load all knowledge graph statuses
const loadAllKnowledgeGraphStatuses = async () => {
  if (projects.value.length === 0) return

  const projectPaths = projects.value.map(p => scopeOf(p.path))

  try {
    // Load task statuses
    const tasks = await knowledgeGraphApi.getTaskStatus(projectPaths)
    if (tasks && Array.isArray(tasks)) {
      const newTaskMap: Record<string, KnowledgeGraphTask> = {}
      let hasRunning = false
      tasks.forEach(task => {
        const key = scopeOf(task.projectPath)
        newTaskMap[key] = task
        if (task.status === 'PENDING' || task.status === 'RUNNING') {
          hasRunning = true
        }
      })
      knowledgeGraphTaskStatusMap.value = newTaskMap
      if (hasRunning) {
        startKgPolling()
      }
    }

    // 单次批量查询所有项目的图谱状态（covers legacy graphs with no task record）
    const newStatusMap: Record<string, { status: string; methodNodeCount: number; callRelationCount: number; entryPointCount: number }> = {}
    try {
      const batchResult = await knowledgeGraphApi.getBatchStatus(projectPaths) as unknown as Array<{
        projectPath: string
        status: string
        methodNodeCount: number
        callRelationCount: number
        entryPointCount: number
      }>
      if (Array.isArray(batchResult)) {
        for (const status of batchResult) {
          if (status && status.projectPath) {
            newStatusMap[scopeOf(status.projectPath)] = {
              status: status.status,
              methodNodeCount: status.methodNodeCount,
              callRelationCount: status.callRelationCount,
              entryPointCount: status.entryPointCount
            }
          }
        }
      }
    } catch (batchErr) {
      // 批量接口失败时不再回退到 N 次单查，直接告警避免雪崩
      console.warn('Failed to load batch knowledge graph statuses:', batchErr)
    }
    knowledgeGraphStatusMap.value = newStatusMap
  } catch (e) {
    console.error('Failed to load knowledge graph statuses:', e)
  }
}

// Generate call chain
// Generate call chain functionality removed (deprecated).

const getStatusType = (row: GitRepositoryInfo) => {
  if (row.source === 'scanned') return row.clean ? 'success' : 'warning'
  const types: Record<string, string> = {
    READY: 'success',
    CLONING: 'warning',
    ERROR: 'danger'
  }
  return types[row.status || ''] || 'info'
}

const getStatusText = (row: GitRepositoryInfo) => {
  if (row.source === 'scanned') return row.clean ? 'Clean' : 'Modified'
  return row.status || 'Unknown'
}

// All repos have git since they were scanned or cloned
const hasGit = (_row: GitRepositoryInfo) => {
  return true
}

// Construct full project path (normalized to forward slashes)
const getProjectPath = (projectName: string) => {
  const dir = appStore.projectDir.replace(/\\/g, '/')
  return `${dir}/${projectName}`
}

// Handle project selection (single row button - selects only this project)
const handleSelect = (row: GitRepositoryInfo) => {
  appStore.selectProject(row.name, row.path)
  ElMessage.success(`已选择项目: ${row.name}`)
}

const handleScan = async () => {
  if (!appStore.projectDirConfigured) {
    ElMessage.warning('请先配置项目目录')
    return
  }
  scanning.value = true
  try {
    const res = await projectApi.scanGitRepos()
    // axios 拦截器已提取 data，res 直接就是仓库数组
    projects.value = Array.isArray(res) ? res : (res as unknown as { data?: GitRepositoryInfo[] })?.data || []
    ElMessage.success(`扫描完成，发现 ${projects.value.length} 个仓库`)
    // Load task statuses and groups in parallel after scan
    await Promise.all([
      loadAllKnowledgeGraphStatuses(),
      loadAllVectorGenerationStatuses(),
      loadGroups()
    ])
    // 表格重画后把已在分析范围里的行勾上，「确认选择 (N)」才和页头的「已选择 N 个」对得上（最终轮 #18）
    await syncSelectionFromStore()
    // 已选项目不在本地仓库清单里（克隆的远端项目在「远端项目」页签）：把那份清单也读出来，勾选和页头提示才对得上
    if (remoteOnlySelected.value.length && !remoteLoaded.value) {
      await loadRemoteProjects()
      await syncSelectionFromStore()
    }
  } catch (error) {
    ElMessage.error('扫描失败')
  } finally {
    scanning.value = false
  }
}

const handleClone = async () => {
  if (!cloneForm.url) {
    ElMessage.warning('请输入仓库地址')
    return
  }
  cloning.value = true
  try {
    await projectApi.clone(cloneForm)
    ElMessage.success('克隆成功')
    showCloneDialog.value = false
    handleScan() // Refresh list after clone
  } catch (error: any) {
    const msg = error?.response?.data?.message || error?.response?.data?.error || error?.message || '克隆失败'
    ElMessage.error(msg)
  } finally {
    cloning.value = false
  }
}

// Show commit dialog
const showCommitDialog = (row: GitRepositoryInfo) => {
  selectedProjectForCommit.value = row.name
  commitDialogVisible.value = true
  loadCommits()
}

// Load commits
const loadCommits = async () => {
  commitsLoading.value = true
  try {
    const path = getProjectPath(selectedProjectForCommit.value)
    const res = await gitApi.getCommits(path, 50)
    commits.value = res || []
  } catch (error) {
    ElMessage.error('加载提交列表失败')
  } finally {
    commitsLoading.value = false
  }
}

// 提交分析 — 远端项目
const showCommitDialogForRemote = (row: RemoteProject) => {
  selectedProjectForCommit.value = row.name
  commitDialogVisible.value = true
  loadCommitsForRemote(row.localPath)
}

const loadCommitsForRemote = async (localPath: string) => {
  commitsLoading.value = true
  try {
    const res = await gitApi.getCommits(localPath, 50)
    commits.value = res || []
  } catch {
    ElMessage.error('加载提交列表失败')
  } finally {
    commitsLoading.value = false
  }
}

/** 取消排队中的建图任务(批量建图点错时的退出通道;构建中的不可取消,后端 409) */
const handleCancelQueuedKg = async (row: GitRepositoryInfo) => {
  try {
    await knowledgeGraphApi.cancelQueuedTask(scopeOf(row.path))
    ElMessage.success('已取消排队')
    loadAllKnowledgeGraphStatuses()
  } catch (e: unknown) {
    const msg = (e as { response?: { data?: { message?: string } } })?.response?.data?.message
    ElMessage.warning(msg || '取消失败')
  }
}

// 图谱刷新 — 远端项目（2026-12-30 统一触发入口：入队增量刷新，进度靠任务轮询）
const handleRefreshProjectRemote = async (row: RemoteProject) => {
  try {
    const res = await knowledgeGraphApi.incrementalGenerate(row.localPath)
    if (res?.success) {
      const normalized = scopeOf(row.localPath)
      if (res.task) {
        knowledgeGraphTaskStatusMap.value = { ...knowledgeGraphTaskStatusMap.value, [normalized]: res.task }
      }
      ElMessage.success('已入队增量刷新，排队中...')
      startKgPolling()
      await loadRemoteProjectTaskStatuses()
    } else {
      ElMessage.info('无变更，图谱已是最新')
    }
  } catch (e: unknown) {
    const status = (e as { response?: { status?: number } })?.response?.status
    const msg = (e as { response?: { data?: { error?: string; message?: string } } })?.response?.data
    if (status === 409) {
      ElMessage.warning(msg?.error || msg?.message || '该项目已有刷新任务在队列中或正在执行')
    } else if (status === 400) {
      ElMessage.warning(msg?.error || msg?.message || '项目路径无效')
    } else {
      ElMessage.error('图谱刷新入队失败')
    }
  }
}

// Handle commit selection
const handleCommitSelection = (selection: GitCommit[]) => {
  selectedCommits.value = selection
}

// Format date
const formatDate = (dateStr: string) => {
  if (!dateStr) return '-'
  return new Date(dateStr).toLocaleString('zh-CN')
}

// Handle code analysis
const handleCodeAnalysis = async () => {
  if (selectedCommits.value.length === 0) return

  analysisLoading.value = true
  try {
    // Build prompt with commit info
    const commitInfos = selectedCommits.value.map(c =>
      `${c.commitId}: ${c.shortMessage} (${c.author})`
    ).join('\n')

    const prompt = `分析以下 Git 提交:\n\n${commitInfos}`
    const workingDirectory = getProjectPath(selectedProjectForCommit.value)

    // 在内置 Agent 会话里开一轮项目绑定的提交分析（外部 Claude 终端已移除）
    const newSession = await ramChatApi.createSession({
      projectPaths: [workingDirectory],
      projectName: workingDirectory,
      initialQuestion: prompt
    })

    commitDialogVisible.value = false
    await router.push({ name: 'RamChatSession', params: { sid: newSession.sessionId } })
  } catch (error) {
    ElMessage.error('创建分析会话失败')
  } finally {
    analysisLoading.value = false
  }
}

// Handle impact analysis
const handleImpactAnalysis = async () => {
  if (selectedCommits.value.length === 0) return

  analysisLoading.value = true
  try {
    // Build prompt with commit info
    const commitInfos = selectedCommits.value.map(c =>
      `${c.commitId}: ${c.shortMessage}`
    ).join('\n')

    const prompt = `分析以下 Git 提交的影响范围:\n\n${commitInfos}`
    const workingDirectory = getProjectPath(selectedProjectForCommit.value)

    // 在内置 Agent 会话里开一轮项目绑定的影响分析（外部 Claude 终端已移除）
    const newSession = await ramChatApi.createSession({
      projectPaths: [workingDirectory],
      projectName: workingDirectory,
      initialQuestion: prompt
    })

    commitDialogVisible.value = false
    await router.push({ name: 'RamChatSession', params: { sid: newSession.sessionId } })
  } catch (error) {
    ElMessage.error('创建分析会话失败')
  } finally {
    analysisLoading.value = false
  }
}

// Handle update all
const handleUpdateAll = async () => {
  if (!appStore.projectDirConfigured) {
    ElMessage.warning('请先配置项目目录')
    return
  }

  updatingAll.value = true
  try {
    const res = await gitApi.updateAll(appStore.projectDir)
    // axios 拦截器已返回 response.data
    updateResult.value = res as unknown as UpdateAllResponse
    updateResultVisible.value = true

    // Refresh project list
    await handleScan()
  } catch (error: any) {
    ElMessage.error(`一键更新失败: ${error.message || error}`)
  } finally {
    updatingAll.value = false
  }
}

onMounted(() => {
  if (appStore.projectDirConfigured) {
    handleScan()
  }
})

onUnmounted(() => {
  stopKgPolling()
  stopVectorPolling()
  stopArchAnalysisPolling()
})

// Generate knowledge graph (async task) — 弹窗勾选语义向量 / 架构现状
const generateDialogVisible = ref(false)
const genVector = ref(true)
const genArchitecture = ref(true)
// 构建模式：reuse（全量-复用）/ wipe（全量-全删）。增量走独立入口，不在此下拉。
const genBuildMode = ref<'reuse' | 'wipe'>('reuse')
const pendingGenerateRow = ref<GitRepositoryInfo | null>(null)
const pendingBatchPaths = ref<string[]>([])

const handleGenerateKnowledgeGraph = (row: GitRepositoryInfo) => {
  if (!appStore.projectDirConfigured) {
    ElMessage.warning('请先配置项目目录')
    return
  }
  pendingGenerateRow.value = row
  genVector.value = true
  genArchitecture.value = true
  generateDialogVisible.value = true
}

const doGenerateKnowledgeGraph = async () => {
  const row = pendingGenerateRow.value
  if (!row) return
  generateDialogVisible.value = false
  const normalizedPath = normalizePath(row.path)
  generatingKnowledgeGraph.value.add(normalizedPath)

  try {
    // 记录防呆时间
    recordGenerateTime(row.path)
    // Start async task
    const task = await knowledgeGraphApi.startGenerateTask(row.path, kgExcludePaths.value, genVector.value, genArchitecture.value, genBuildMode.value)
    if (task) {
      knowledgeGraphTaskStatusMap.value = {
        ...knowledgeGraphTaskStatusMap.value,
        [scopeOf(row.path)]: task
      }
      ElMessage.success('已开始生成知识图谱')
      startKgPolling()
    }
  } catch (error: any) {
    // Handle different error types
    if (error.response?.status === 409) {
      const errorData = error.response.data
      ElMessage.warning(errorData?.message || '该项目已有知识图谱生成任务在执行中')
      if (errorData?.runningTask) {
        knowledgeGraphTaskStatusMap.value = {
          ...knowledgeGraphTaskStatusMap.value,
          [scopeOf(row.path)]: errorData.runningTask
        }
        startKgPolling()
      }
    } else if (error.response?.status === 400) {
      const errorData = error.response.data
      ElMessage.error(errorData?.message || '项目路径不存在')
    } else {
      ElMessage.error(`启动知识图谱生成失败: ${error.message || error}`)
    }
  } finally {
    generatingKnowledgeGraph.value.delete(normalizedPath)
  }
}

// Generate vector (description + vector generation)
const doGenerateVector = async (row: GitRepositoryInfo, mode: 'full' | 'incremental') => {
  const normalizedPath = normalizePath(row.path)
  generatingVector.value.add(normalizedPath)

  try {
    recordGenerateTime(row.path)
    const result = mode === 'full'
      ? await regenerateAll(row.path)
      : await startVectorGeneration(row.path)
    if (result) {
      vectorGenerationStatusMap.value = {
        ...vectorGenerationStatusMap.value,
        [scopeOf(row.path)]: {
          id: 0,
          projectPath: scopeOf(row.path),
          status: 'PENDING',
          totalMethods: 0,
          processedMethods: 0,
          startTime: null,
          endTime: null,
          costTimeMs: null,
          errorMessage: null
        }
      }
      ElMessage.success(mode === 'full' ? '已开始全量重新生成描述和向量' : '已开始增量生成描述和向量')
      startVectorPolling()
    }
  } catch (error: any) {
    if (error.response?.status === 409) {
      const errorData = error.response.data
      ElMessage.warning(errorData?.message || '该项目已有向量生成任务在执行中')
      if (errorData?.runningTask) {
        vectorGenerationStatusMap.value = {
          ...vectorGenerationStatusMap.value,
          [scopeOf(row.path)]: errorData.runningTask
        }
        startVectorPolling()
      }
    } else if (error.response?.status === 400) {
      const errorData = error.response.data
      ElMessage.error(errorData?.message || '项目路径不存在')
    } else {
      ElMessage.error(`启动向量生成失败: ${error.message || error}`)
    }
  } finally {
    generatingVector.value.delete(normalizedPath)
  }
}

const handleGenerateVector = async (row: GitRepositoryInfo) => {
  if (!appStore.projectDirConfigured) {
    ElMessage.warning('请先配置项目目录')
    return
  }

  try {
    await ElMessageBox.confirm(
      '请选择描述和向量的生成方式：\n\n• 全量：清除该项目所有已有描述和向量后重新生成\n• 增量：仅补齐缺失的描述和向量',
      '生成描述和向量',
      {
        confirmButtonText: '全量生成',
        cancelButtonText: '增量生成',
        distinguishCancelAndClose: true,
        type: 'info'
      }
    )
    doGenerateVector(row, 'full')
  } catch (action: any) {
    if (action === 'cancel') {
      doGenerateVector(row, 'incremental')
    }
  }
}

// 独立触发架构现状分析（领域划分）
const analyzingArchitecture = ref(new Set<string>())
let archAnalysisTimer: ReturnType<typeof setInterval> | null = null
let archAnalysisStartedAt = 0

const stopArchAnalysisPolling = () => {
  if (archAnalysisTimer) {
    clearInterval(archAnalysisTimer)
    archAnalysisTimer = null
  }
}

const startArchAnalysisPolling = (paths: string[]) => {
  if (archAnalysisTimer) return
  archAnalysisStartedAt = Date.now()
  archAnalysisTimer = setInterval(async () => {
    if (Date.now() - archAnalysisStartedAt > ARCH_POLLING_MAX_MS) {
      stopArchAnalysisPolling()
      paths.forEach(p => analyzingArchitecture.value.delete(normalizePath(p)))
      ElMessage.warning('架构现状分析时间过长，已停止自动刷新，请手动刷新查看状态')
      return
    }
    try {
      const tasks = await knowledgeGraphApi.getArchAnalysisStatus(paths)
      const running = (tasks || []).filter(t => t.status === 'PENDING' || t.status === 'RUNNING')
      if (running.length > 0) return

      stopArchAnalysisPolling()
      paths.forEach(p => analyzingArchitecture.value.delete(normalizePath(p)))
      const failed = (tasks || []).filter(t => t.status === 'FAILED')
      if (failed.length > 0) {
        ElMessage.error(`架构现状分析失败: ${failed[0].errorMessage || '未知错误'}`)
      } else {
        ElMessage.success('架构现状分析（领域划分）已完成')
      }
    } catch (e) {
      stopArchAnalysisPolling()
      paths.forEach(p => analyzingArchitecture.value.delete(normalizePath(p)))
      console.error('Failed to poll architecture analysis status:', e)
    }
  }, 5000)
}

const handleArchitectureAnalysis = async (row: GitRepositoryInfo) => {
  if (!appStore.projectDirConfigured) {
    ElMessage.warning('请先配置项目目录')
    return
  }
  const normalizedPath = normalizePath(row.path)
  analyzingArchitecture.value.add(normalizedPath)
  try {
    await knowledgeGraphApi.runArchitectureAnalysis([row.path])
    ElMessage.success('已提交架构现状分析（领域划分），后台执行中')
    startArchAnalysisPolling([row.path])
  } catch (error: any) {
    analyzingArchitecture.value.delete(normalizedPath)
    ElMessage.error(`架构现状分析提交失败: ${error.message || error}`)
  }
}
// ============================================================
// Multi-select & Cross-service Build
// ============================================================
const selectedProjects = ref<GitRepositoryInfo[]>([])
const selectedRemoteProjects = ref<RemoteProject[]>([])
/** 分组表格实例（和 groupedProjects 同序），用来把已在分析范围里的行勾上 */
const groupTables = ref<TableInstance[]>([])
/** 远端项目分组表格实例（和 groupedRemoteProjects 同序） */
const remoteGroupTables = ref<TableInstance[]>([])

/** 已选项目里不在本地仓库清单中的那些：要么是克隆的远端项目（在「远端项目」页签里），要么两边清单都没有 */
const remoteOnlySelected = computed(() => selectedOutsideList(
  appStore.selectedProjects.map(p => p.path),
  projects.value.map(p => p.path),
))
/** 页头「已选择 N 个」后面那句补充：这些项目在哪、怎么换 */
const scopeHint = computed(() => (remoteOnlySelected.value.length
  ? selectionScopeHint(
    appStore.selectedProjects.map(p => p.path),
    projects.value.map(p => p.path),
    remoteLoaded.value ? remoteProjects.value.filter(p => p.cloneStatus === 'CLONED').map(p => p.localPath) : null,
  )
  : ''))

/**
 * 把已经在分析范围里的项目带进这一页的勾选（最终轮 #18）。
 * 以前这里只给行打个「已选择」的标签，表格的勾选框和「确认选择 (N)」并不认它——页头写着已选 1 个，
 * 按钮却是灰的 (0)。两个入口（顶栏抽屉、这一页）对「当前选了什么」从此是同一个数。
 * 本地、远端两个页签的表格都对齐：已选的项目可能在任意一边。
 */
async function syncSelectionFromStore() {
  const selectedPaths = new Set(appStore.selectedProjects.map(p => normalizePath(p.path)))
  if (!selectedPaths.size) return
  await nextTick()
  // 按下标和分组对齐（同一个 v-for 渲染出来的，顺序一致）；toggleRowSelection 会走 selection-change，计数自己跟上
  groupedProjects.value.forEach((group, index) => {
    const table = groupTables.value[index]
    if (!table) return
    group.projects
      .filter(p => selectedPaths.has(normalizePath(p.path)))
      .forEach(row => table.toggleRowSelection(row, true))
  })
  groupedRemoteProjects.value.forEach((group, index) => {
    const table = remoteGroupTables.value[index]
    if (!table) return
    group.projects
      .filter(p => p.cloneStatus === 'CLONED' && selectedPaths.has(normalizePath(p.localPath || '')))
      .forEach(row => table.toggleRowSelection(row, true))
  })
  // 兜底：表格实例还没就位时，至少让计数和页头一致
  if (!groupTables.value.length) {
    const selected = projects.value.filter(p => selectedPaths.has(normalizePath(p.path)))
    const pickedByGroup = new Map<string, GitRepositoryInfo[]>()
    for (const p of selected) {
      const group = groupedProjects.value.find(g => g.projects.includes(p))
      const key = group?.group?.appId || 'ungrouped'
      pickedByGroup.set(key, [...(pickedByGroup.get(key) ?? []), p])
    }
    pickedByGroup.forEach((picked, key) => groupSelections.value.set(key, picked))
    mergeAllGroupSelections()
  }
  if (!remoteGroupTables.value.length && remoteProjects.value.length) {
    const pickedByGroup = new Map<string, RemoteProject[]>()
    for (const p of remoteProjects.value) {
      if (p.cloneStatus !== 'CLONED' || !selectedPaths.has(normalizePath(p.localPath || ''))) continue
      const group = groupedRemoteProjects.value.find(g => g.projects.includes(p))
      const key = group?.group?.appId || 'ungrouped'
      pickedByGroup.set(key, [...(pickedByGroup.get(key) ?? []), p])
    }
    pickedByGroup.forEach((picked, key) => remoteGroupSelections.value.set(key, picked))
    mergeAllRemoteGroupSelections()
  }
}

/** 确认多选：将表格勾选的项目设置为全局选中 */
function handleConfirmMultiSelect() {
  if (selectedProjects.value.length === 0) {
    ElMessage.warning('请先在表格中勾选项目')
    return
  }
  const projects = selectedProjects.value.map(p => ({ name: p.name, path: p.path }))
  appStore.selectProjects(projects)
  const names = projects.map(p => p.name)
  ElMessage.success(`已选择 ${names.length} 个项目: ${names.join(', ')}`)
}

/** 远端项目选择：与本地项目行为一致，写入 appStore */
function handleRemoteConfirmMultiSelect() {
  if (selectedRemoteProjects.value.length === 0) {
    ElMessage.warning('请先在表格中勾选项目')
    return
  }
  const clonedProjects = selectedRemoteProjects.value.filter(p => p.cloneStatus === 'CLONED')
  if (clonedProjects.length === 0) {
    ElMessage.warning('请选择已克隆的项目')
    return
  }
  const projects = clonedProjects.map(p => ({ name: p.name, path: p.localPath }))
  appStore.selectProjects(projects)
  const names = projects.map(p => p.name)
  ElMessage.success(`已选择 ${names.length} 个项目: ${names.join(', ')}`)
}

// 术语配置 — 远端项目
const openGlossaryDialogForRemote = () => {
  const cloned = remoteProjects.value.filter(p => p.cloneStatus === 'CLONED')
  if (cloned.length >= 1) {
    glossaryProjectPath.value = normalizePath(cloned[0].localPath)
  } else {
    glossaryProjectPath.value = ''
  }
  showGlossaryDialog.value = true
  if (glossaryProjectPath.value) loadGlossaryTerms()
}

// 批量生成图谱 — 远端项目
const selectedRemoteClonedProjects = computed(() =>
  selectedRemoteProjects.value.filter((p: RemoteProject) => p.cloneStatus === 'CLONED')
)

const handleBatchGenerateKGRemote = async () => {
  if (selectedRemoteClonedProjects.value.length === 0) {
    ElMessage.warning('请先勾选已克隆的项目')
    return
  }
  // 弹窗勾选后处理项，确认后批量入队
  pendingGenerateRow.value = null
  pendingBatchPaths.value = selectedRemoteClonedProjects.value.map((p: RemoteProject) => scopeOf(p.localPath))
  genVector.value = true
  genArchitecture.value = true
  generateDialogVisible.value = true
}

const batchGeneratingKG = ref(false)

async function handleBatchGenerateKG() {
  if (selectedProjects.value.length === 0) {
    ElMessage.warning('请先在表格中勾选项目')
    return
  }
  // 弹窗勾选后处理项（语义&向量 / 架构现状），确认后批量入队
  pendingGenerateRow.value = null
  pendingBatchPaths.value = selectedProjects.value.map(p => scopeOf(p.path))
  genVector.value = true
  genArchitecture.value = true
  generateDialogVisible.value = true
}

const doBatchGenerateKG = async () => {
  generateDialogVisible.value = false
  const paths = pendingBatchPaths.value
  if (paths.length === 0) return
  batchGeneratingKG.value = true
  try {
    const tasks = await knowledgeGraphApi.startGenerateTaskBatch(
      paths,
      kgExcludePaths.value.length > 0 ? kgExcludePaths.value : undefined,
      genVector.value,
      genArchitecture.value,
      genBuildMode.value
    )
    if (tasks && tasks.length > 0) {
      // 更新任务状态 map
      for (const task of tasks) {
        const normalizedPath = scopeOf(task.projectPath)
        knowledgeGraphTaskStatusMap.value = {
          ...knowledgeGraphTaskStatusMap.value,
          [normalizedPath]: task
        }
      }
      ElMessage.success(`已入队 ${tasks.length} 个项目，排队生成中...`)
      startKgPolling()
    }
  } catch (error: any) {
    ElMessage.error(`批量生成入队失败: ${error.message || error}`)
  } finally {
    batchGeneratingKG.value = false
  }
}

async function handleRefreshProject(project: { path: string }) {
  try {
    const res = await knowledgeGraphApi.incrementalGenerate(project.path)
    if (res?.success) {
      const normalized = scopeOf(project.path)
      if (res.task) {
        knowledgeGraphTaskStatusMap.value = { ...knowledgeGraphTaskStatusMap.value, [normalized]: res.task }
      }
      ElMessage.success('已入队增量刷新，排队中...')
      startKgPolling()
      await loadAllKnowledgeGraphStatuses()
    } else {
      ElMessage.info('无变更，图谱已是最新')
    }
  } catch (e: unknown) {
    const status = (e as { response?: { status?: number } })?.response?.status
    const msg = (e as { response?: { data?: { error?: string; message?: string } } })?.response?.data
    if (status === 409) {
      ElMessage.warning(msg?.error || msg?.message || '该项目已有刷新任务在队列中或正在执行')
    } else if (status === 400) {
      ElMessage.warning(msg?.error || msg?.message || '项目路径无效')
    } else {
      ElMessage.error('图谱刷新入队失败')
    }
  }
}

// ============================================================
// Tabs
// ============================================================
const activeTab = ref('local')
/** 远端清单是否已经读出来。是 ref：页头的「在远端项目页签里」要跟着它变 */
const remoteLoaded = ref(false)

const handleTabChange = (tab: string | number) => {
  if (tab === 'remote' && !remoteLoaded.value) {
    // 清单到位后再把已在分析范围里的行勾上（最终轮 #18）
    loadRemoteProjects().then(() => syncSelectionFromStore())
  }
}

// ============================================================
// Remote Projects
// ============================================================
const remoteProjects = ref<RemoteProject[]>([])
const remoteLoading = ref(false)
const showRemoteDialog = ref(false)
const remoteIsEdit = ref(false)
const remoteEditId = ref<number | null>(null)
const remoteSubmitting = ref(false)
const remoteForm = ref<CreateRemoteProjectRequest & { password?: string; token?: string; groupId?: string }>({
  name: '',
  gitUrl: '',
  username: '',
  password: '',
  branch: 'main',
  authType: 'PASSWORD',
  sshKeyPath: '',
  token: '',
  groupId: undefined
})

// 远端项目分组状态（与本地项目分组展示一致）
const expandedRemoteGroups = ref<string[]>([])
const remoteGroupSelectionState = ref<Map<string, boolean>>(new Map())
const remoteGroupSelections = ref<Map<string, RemoteProject[]>>(new Map())

// 按分组归类远端项目 computed
interface RemoteGroupedProjects {
  group: { appId: string; appName: string } | null
  projects: RemoteProject[]
}
const groupedRemoteProjects = computed<RemoteGroupedProjects[]>(() => {
  // 单次遍历分组（避免 O(n²)：原实现外层 groupMap × 内层 filter 全表扫）。
  // 归属以 groupId 为准（groupName 仅作展示名，缺 groupName 时回退 groupId），
  // 保证「有 groupId 无 groupName」的项目仍归入其分组，与原 filter 逻辑等价。
  const groupProjectsMap = new Map<string, { appId: string; appName: string; projects: RemoteProject[] }>()
  const ungrouped: RemoteProject[] = []

  remoteProjects.value.forEach(p => {
    if (p.groupId) {
      let bucket = groupProjectsMap.get(p.groupId)
      if (!bucket) {
        bucket = { appId: p.groupId, appName: p.groupName || p.groupId, projects: [] }
        groupProjectsMap.set(p.groupId, bucket)
      }
      bucket.projects.push(p)
    } else {
      ungrouped.push(p)
    }
  })

  const result: RemoteGroupedProjects[] = []
  for (const [, bucket] of groupProjectsMap) {
    result.push({ group: { appId: bucket.appId, appName: bucket.appName }, projects: bucket.projects })
  }
  if (ungrouped.length > 0) {
    result.push({ group: null, projects: ungrouped })
  }

  return result
})

// 远端分组选择处理
const toggleRemoteGroupSelection = (groupKey: string, groupProjects: RemoteProject[]) => {
  const currentState = remoteGroupSelectionState.value.get(groupKey) || false
  const newState = !currentState
  remoteGroupSelectionState.value.set(groupKey, newState)

  if (newState) {
    remoteGroupSelections.value.set(groupKey, [...groupProjects])
  } else {
    remoteGroupSelections.value.set(groupKey, [])
  }
  mergeAllRemoteGroupSelections()
}

const mergeAllRemoteGroupSelections = () => {
  const allSelection: RemoteProject[] = []
  remoteGroupSelections.value.forEach((selection) => {
    allSelection.push(...selection)
  })
  selectedRemoteProjects.value = allSelection
}

const handleRemoteGroupSelectionChange = (groupKey: string, selection: RemoteProject[]) => {
  remoteGroupSelections.value.set(groupKey, selection)
  const group = groupedRemoteProjects.value.find(g => (g.group?.appId || 'ungrouped') === groupKey)
  if (group) {
    remoteGroupSelectionState.value.set(groupKey, selection.length === group.projects.length && group.projects.length > 0)
  }
  mergeAllRemoteGroupSelections()
}

const remoteCloneStatusType = (status: string) => {
  const map: Record<string, string> = {
    PENDING: 'info',
    CLONING: 'warning',
    CLONED: 'success',
    FAILED: 'danger'
  }
  return map[status] || 'info'
}

const remoteCloneStatusText = (status: string) => {
  const map: Record<string, string> = {
    PENDING: '未克隆',
    CLONING: '克隆中',
    CLONED: '已克隆',
    FAILED: '失败'
  }
  return map[status] || status
}

// last_sync_at 在库里是秒；后端 Long 又序列化成字符串，所以按秒、且先转数字再格式化
const formatTimestamp = (ts: number | string | null): string => {
  return formatEpoch(ts, { seconds: true, fallback: '-', locale: 'zh-CN' })
}

const loadRemoteProjects = async () => {
  remoteLoading.value = true
  try {
    remoteProjects.value = await listRemoteProjects() as unknown as RemoteProject[]
    remoteLoaded.value = true
    // 加载已克隆远端项目的 KG/向量任务状态
    await loadRemoteProjectTaskStatuses()
  } catch {
    ElMessage.error('加载远端项目列表失败')
  } finally {
    remoteLoading.value = false
  }
}

/** 加载已克隆远端项目的图谱/向量任务状态 */
const loadRemoteProjectTaskStatuses = async () => {
  const clonedPaths = remoteProjects.value
    .filter(p => p.cloneStatus === 'CLONED' && p.localPath)
    .map(p => scopeOf(p.localPath))
  if (clonedPaths.length === 0) return

  try {
    const tasks = await knowledgeGraphApi.getTaskStatus(clonedPaths)
    if (tasks && Array.isArray(tasks)) {
      const newMap = { ...knowledgeGraphTaskStatusMap.value }
      let hasRunning = false
      tasks.forEach(task => {
        const key = scopeOf(task.projectPath)
        newMap[key] = task
        if (task.status === 'PENDING' || task.status === 'RUNNING') hasRunning = true
      })
      knowledgeGraphTaskStatusMap.value = newMap
      if (hasRunning) startKgPolling()
    }

    const newStatusMap = { ...knowledgeGraphStatusMap.value }
    try {
      const batchResult = await knowledgeGraphApi.getBatchStatus(clonedPaths)
      batchResult.forEach(item => {
        if (item.projectPath) {
          newStatusMap[scopeOf(item.projectPath)] = item
        }
      })
      knowledgeGraphStatusMap.value = newStatusMap
    } catch { /* non-critical */ }

    // 加载远端项目的向量生成状态
    try {
      const vectorTasks = await getVectorGenerationStatusBatch(clonedPaths)
      if (vectorTasks && Array.isArray(vectorTasks)) {
        const newVectorMap = { ...vectorGenerationStatusMap.value }
        let hasRunning = false
        vectorTasks.forEach(task => {
          if (task) {
            newVectorMap[scopeOf(task.projectPath)] = task
            if (task.status === 'PENDING' || task.status === 'RUNNING') hasRunning = true
          }
        })
        vectorGenerationStatusMap.value = newVectorMap
        if (hasRunning) startVectorPolling()
      }
    } catch { /* non-critical */ }
  } catch { /* non-critical */ }
}

const handleAddRemote = () => {
  remoteIsEdit.value = false
  remoteEditId.value = null
  remoteForm.value = { name: '', gitUrl: '', username: '', password: '', branch: 'main', authType: 'PASSWORD', sshKeyPath: '', token: '', groupId: undefined }
  showRemoteDialog.value = true
}

const handleAuthTypeChange = () => {
  if (remoteForm.value.authType !== 'PASSWORD') {
    remoteForm.value.username = ''
    remoteForm.value.password = ''
  }
  if (remoteForm.value.authType !== 'SSH_KEY') {
    remoteForm.value.sshKeyPath = ''
  }
  if (remoteForm.value.authType !== 'TOKEN') {
    remoteForm.value.token = ''
  }
}

const handleEditRemote = (row: RemoteProject) => {
  remoteIsEdit.value = true
  remoteEditId.value = row.id
  remoteForm.value = {
    name: row.name,
    gitUrl: row.gitUrl,
    username: row.username || '',
    password: '',
    branch: row.branch,
    authType: row.authType || 'PASSWORD',
    sshKeyPath: row.sshKeyPath || '',
    token: '',
    groupId: row.groupId || undefined
  }
  showRemoteDialog.value = true
}

const handleRemoteSubmit = async () => {
  if (!remoteForm.value.name.trim() || !remoteForm.value.gitUrl.trim()) {
    ElMessage.warning('项目名称和Git地址不能为空')
    return
  }
  // 验证认证方式相关字段
  if (remoteForm.value.authType === 'SSH_KEY' && !remoteForm.value.sshKeyPath?.trim()) {
    ElMessage.warning('SSH密钥认证需要填写私钥路径')
    return
  }
  if (remoteForm.value.authType === 'TOKEN' && !remoteForm.value.token?.trim()) {
    ElMessage.warning('Token认证需要填写Token')
    return
  }
  remoteSubmitting.value = true
  try {
    const payload: CreateRemoteProjectRequest = {
      name: remoteForm.value.name.trim(),
      gitUrl: remoteForm.value.gitUrl.trim(),
      branch: remoteForm.value.branch?.trim() || 'main',
      authType: remoteForm.value.authType,
      groupId: remoteForm.value.groupId || undefined
    }
    // 根据认证方式填充相关字段
    if (remoteForm.value.authType === 'PASSWORD') {
      payload.username = remoteForm.value.username?.trim() || undefined
      payload.password = remoteForm.value.password?.trim() || undefined
    } else if (remoteForm.value.authType === 'SSH_KEY') {
      payload.sshKeyPath = remoteForm.value.sshKeyPath?.trim() || undefined
    } else if (remoteForm.value.authType === 'TOKEN') {
      payload.token = remoteForm.value.token?.trim() || undefined
    }
    if (remoteIsEdit.value && remoteEditId.value != null) {
      await updateRemoteProject(remoteEditId.value, payload as UpdateRemoteProjectRequest)
      ElMessage.success('远端项目已更新')
    } else {
      await createRemoteProject(payload)
      ElMessage.success('远端项目已创建')
    }
    showRemoteDialog.value = false
    await loadRemoteProjects()
  } catch {
    ElMessage.error(remoteIsEdit.value ? '更新失败' : '创建失败')
  } finally {
    remoteSubmitting.value = false
  }
}

const handleCloneRemote = async (row: RemoteProject) => {
  try {
    await cloneRemoteProject(row.id)
    ElMessage.success(`开始克隆: ${row.name}`)
    // Poll for clone status to surface errors
    const pollInterval = setInterval(async () => {
      await loadRemoteProjects()
      const updated = remoteProjects.value.find((p: RemoteProject) => p.id === row.id)
      if (updated && updated.cloneStatus !== 'CLONING') {
        clearInterval(pollInterval)
        if (updated.cloneStatus === 'FAILED') {
          ElMessage.error(`克隆失败: ${updated.cloneError || '未知错误'}`)
        } else if (updated.cloneStatus === 'CLONED') {
          ElMessage.success(`克隆成功: ${row.name}`)
        }
      }
    }, 3000)
    // Stop polling after 5 minutes
    setTimeout(() => clearInterval(pollInterval), 300000)
  } catch {
    ElMessage.error('克隆请求失败')
  }
}

const handlePullRemote = async (row: RemoteProject) => {
  try {
    await pullRemoteProject(row.id)
    ElMessage.success(`拉取成功: ${row.name}`)
    await loadRemoteProjects()
  } catch {
    ElMessage.error('拉取失败')
  }
}

const handleDeleteRemote = async (row: RemoteProject) => {
  try {
    await ElMessageBox.confirm(`确定要删除远端项目 ${row.name} 吗？`, '确认删除', { type: 'warning' })
    await deleteRemoteProject(row.id)
    ElMessage.success('已删除')
    await loadRemoteProjects()
  } catch {
    // user cancelled or error
  }
}

const handleRemoteGenerateKg = (row: RemoteProject) => {
  handleGenerateKnowledgeGraph({ name: row.name, path: row.localPath } as GitRepositoryInfo)
}

const handleRemoteArchitectureAnalysis = (row: RemoteProject) => {
  handleArchitectureAnalysis({ name: row.name, path: row.localPath } as GitRepositoryInfo)
}

const handleRemoteGenerateVector = (row: RemoteProject) => {
  // 远端项目不需要本地项目目录，直接走选择流程
  const fakeRow = { name: row.name, path: row.localPath } as GitRepositoryInfo
  ElMessageBox.confirm(
    '请选择描述和向量的生成方式：\n\n• 全量：清除该项目所有已有描述和向量后重新生成\n• 增量：仅补齐缺失的描述和向量',
    '生成描述和向量',
    {
      confirmButtonText: '全量生成',
      cancelButtonText: '增量生成',
      distinguishCancelAndClose: true,
      type: 'info'
    }
  ).then(() => {
    doGenerateVector(fakeRow, 'full')
  }).catch((action: any) => {
    if (action === 'cancel') {
      doGenerateVector(fakeRow, 'incremental')
    }
  })
}

// ============================================================
// Schedule Config
// ============================================================
const showScheduleDialog = ref(false)
const scheduleProjectPath = ref('')
const scheduleEditId = ref<number | null>(null)
const scheduleLoading = ref(false)
const scheduleForm = ref({
  cronExpression: '',
  buildMode: 'REUSE' as 'INCREMENTAL' | 'REUSE' | 'WIPE',
  enabled: true,
  gitPullEnabled: false,
  branch: '',
  refreshDescription: false,
  refreshArchitecture: false
})

const openScheduleDialog = async (row: RemoteProject) => {
  scheduleProjectPath.value = row.localPath
  scheduleEditId.value = null
  scheduleForm.value = { cronExpression: '', buildMode: 'REUSE', enabled: true, gitPullEnabled: false, branch: '', refreshDescription: false, refreshArchitecture: false }
  showScheduleDialog.value = true

  try {
    const schedules = await listKgSchedules() as unknown as Array<{ id: number; projectPath: string; cronExpression: string; buildMode: 'INCREMENTAL' | 'REUSE' | 'WIPE'; enabled: boolean; gitPullEnabled: boolean; branch: string; refreshDescription: boolean; refreshArchitecture: boolean }>
    const match = schedules.find(s => normalizePath(s.projectPath) === normalizePath(row.localPath)
      || normalizePath(s.projectPath) === scopeOf(row.localPath))
    if (match) {
      scheduleEditId.value = match.id
      scheduleForm.value = {
        cronExpression: match.cronExpression,
        buildMode: match.buildMode,
        enabled: match.enabled,
        gitPullEnabled: match.gitPullEnabled,
        branch: match.branch || '',
        refreshDescription: match.refreshDescription,
        refreshArchitecture: match.refreshArchitecture
      }
    }
  } catch {
    // no existing schedule, form stays empty
  }
}

const handleScheduleSubmit = async () => {
  if (!scheduleForm.value.cronExpression.trim()) {
    ElMessage.warning('Cron表达式不能为空')
    return
  }
  scheduleLoading.value = true
  try {
    if (scheduleEditId.value != null) {
      await updateKgSchedule(scheduleEditId.value, {
        projectPath: scopeOf(scheduleProjectPath.value),
        cronExpression: scheduleForm.value.cronExpression.trim(),
        buildMode: scheduleForm.value.buildMode,
        enabled: scheduleForm.value.enabled,
        gitPullEnabled: scheduleForm.value.gitPullEnabled,
        branch: scheduleForm.value.branch,
        refreshDescription: scheduleForm.value.refreshDescription,
        refreshArchitecture: scheduleForm.value.refreshArchitecture
      })
      ElMessage.success('定时任务已更新')
    } else {
      await createKgSchedule({
        projectPath: scopeOf(scheduleProjectPath.value),
        cronExpression: scheduleForm.value.cronExpression.trim(),
        buildMode: scheduleForm.value.buildMode,
        gitPullEnabled: scheduleForm.value.gitPullEnabled,
        branch: scheduleForm.value.branch,
        refreshDescription: scheduleForm.value.refreshDescription,
        refreshArchitecture: scheduleForm.value.refreshArchitecture
      })
      ElMessage.success('定时任务已创建')
    }
    showScheduleDialog.value = false
  } catch {
    ElMessage.error('保存定时任务失败')
  } finally {
    scheduleLoading.value = false
  }
}
</script>

<style scoped>
.guidance-alert {
  margin-bottom: 16px;
}

/* 页头「已选择 N 个」下面的一句补充：已选项目在远端页签里 / 不在当前清单里（最终轮 #18） */
.scope-hint {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
  margin: -8px 0 16px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--el-text-color-regular);
}

.schedule-hint {
  margin-left: 8px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.card-header {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 12px;
}

/* 标题独占一行(V3 页头规范):8 个工具栏按钮换行时不再和标题争同一行 */
.card-header > span {
  flex: none;
  white-space: nowrap;
  font-family: var(--font-display);
  font-size: var(--fs-20);
  font-weight: 600;
  line-height: 1.3;
}

.header-buttons {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  min-width: 0;
}

/* 工具栏统一为次级描边按钮:8 个彩色实心按钮(info/warning/success/primary)抢视线,
   页面真正的主动作是表格里的「选择 / 生成图谱」 */
.header-buttons .el-button:not(.is-plain) {
  --el-button-bg-color: var(--color-surface);
  --el-button-text-color: var(--color-text-primary);
  --el-button-border-color: var(--color-border-strong);
  --el-button-hover-bg-color: var(--color-surface-2);
  --el-button-hover-text-color: var(--color-text-primary);
  --el-button-hover-border-color: var(--color-border-strong);
}

.group-header {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
}

.group-header .el-checkbox {
  margin-right: 4px;
}

.group-name {
  font-weight: 600;
  font-size: 14px;
}

.project-name-cell {
  display: flex;
  align-items: center;
  gap: 8px;
}

.check-icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
}

.text-muted {
  color: var(--el-text-color-secondary);
}

/* Status indicator styles */
.status-indicator {
  display: flex;
  align-items: center;
  gap: 6px;
}

.status-dot {
  width: 12px;
  height: 12px;
  border-radius: 50%;
  display: inline-block;
  position: relative;
}

.status-none {
  background-color: var(--el-text-color-placeholder);
  box-shadow: 0 0 4px rgba(192, 196, 204, 0.5);
}

.status-pending {
  background-color: var(--color-warn);
  box-shadow: 0 0 8px rgba(230, 162, 60, 0.7);
  animation: pulse-pending 1.5s ease-in-out infinite;
}

.status-running {
  background-color: var(--el-color-primary);
  box-shadow: 0 0 12px rgba(64, 158, 255, 0.8);
  animation: pulse-running 0.8s ease-in-out infinite;
}

.status-completed {
  background-color: var(--color-success);
  box-shadow: 0 0 6px rgba(103, 194, 58, 0.6);
}

.status-completed::after {
  content: '';
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  border-radius: 50%;
  background-color: rgba(103, 194, 58, 0.3);
  animation: completed-ring 0.5s ease-out forwards;
}

.status-failed {
  background-color: var(--color-danger);
  box-shadow: 0 0 6px rgba(245, 108, 108, 0.6);
  animation: pulse-failed 2s ease-in-out infinite;
}

@keyframes pulse-pending {
  0%, 100% {
    opacity: 1;
    transform: scale(1);
    box-shadow: 0 0 8px rgba(230, 162, 60, 0.7);
  }
  50% {
    opacity: 0.7;
    transform: scale(1.1);
    box-shadow: 0 0 16px rgba(230, 162, 60, 0.9);
  }
}

@keyframes pulse-running {
  0%, 100% {
    opacity: 1;
    transform: scale(1);
    box-shadow: 0 0 12px rgba(64, 158, 255, 0.8);
  }
  50% {
    opacity: 0.6;
    transform: scale(1.2);
    box-shadow: 0 0 24px rgba(64, 158, 255, 1);
  }
}

@keyframes pulse-failed {
  0%, 100% {
    box-shadow: 0 0 6px rgba(245, 108, 108, 0.6);
  }
  50% {
    box-shadow: 0 0 12px rgba(245, 108, 108, 0.9);
  }
}

@keyframes completed-ring {
  0% {
    transform: scale(1);
    opacity: 1;
  }
  100% {
    transform: scale(2);
    opacity: 0;
  }
}

.status-text {
  font-size: 12px;
  color: var(--el-text-color-regular);
}

/* Vector status styles */
.vector-status {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
}

.progress-text {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}

/* Commit dialog styles */
.commit-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 16px;
  font-weight: 500;
}

.loading-container {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  padding: 40px;
  color: var(--el-text-color-secondary);
}

/* Update result styles */
.update-result {
  margin-top: 16px;
}

.mt-4 {
  margin-top: 16px;
}

.kg-status-header {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  justify-content: center;
}

.kg-exclude-hint {
  font-size: 13px;
  color: var(--el-text-color-regular);
  line-height: 1.6;
}

.kg-exclude-hint code {
  background: var(--el-border-color-lighter);
  padding: 1px 6px;
  border-radius: 3px;
  font-size: 12px;
}

.kg-exclude-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  min-height: 32px;
}

.kg-exclude-tag {
  margin: 0;
}

.glossary-hint {
  font-size: 13px;
  color: var(--el-text-color-regular);
  line-height: 1.6;
  margin-bottom: 16px;
}

.glossary-project-select {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
  font-size: 14px;
}

.tab-header {
  margin-bottom: 16px;
}
</style>