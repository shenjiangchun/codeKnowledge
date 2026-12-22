<template>
  <div class="issue-list">
    <TeamPageHeader title="Issues" description="团队的任务与技术债都在这里：建单、指派、流转、评论。">
      <template #context>
        <TeamProjectSelect />
      </template>
      <el-button type="primary" :disabled="!canCreateNow" :title="createTitle" @click="openCreate">新建 Issue</el-button>
      <el-button :disabled="!projectId || !isPrivileged || scope !== 'project'" @click="openColumns">自定义列</el-button>
    </TeamPageHeader>

    <div v-if="!ready" v-loading="true" class="loading-block" />

    <NoTeamProject v-else-if="!projectId" />

    <template v-else>
      <el-alert v-if="!isMember && scope === 'project'" type="info" :closable="false" show-icon class="mb"
        :title="`你还不是「${project?.name ?? '这个项目'}」的成员：可以查看，建单和评论要先加入项目。`">
        <router-link to="/admin/projects" class="link">去「团队项目」申请加入</router-link>
      </el-alert>

      <!-- 范围：只做当前项目，还是看我加入的全部项目（P40） -->
      <div v-if="joinedProjects.length > 1" class="scope-bar">
        <el-radio-group v-model="scope" size="small" @change="onScopeChange">
          <el-radio-button value="project">当前项目</el-radio-button>
          <el-radio-button value="all">我加入的全部项目（{{ joinedProjects.length }} 个）</el-radio-button>
        </el-radio-group>
        <span class="muted">
          {{ scope === 'all' ? '把你加入的每个团队项目的 issue 放在一起看；点开某一条就是在它自己的项目里操作。' : `只看「${project?.name}」` }}
        </span>
      </div>

      <!-- 快速筛选：全部 / 我负责的 / 未指派 -->
      <div class="quick-tabs" role="tablist" aria-label="快速筛选">
        <button
          v-for="tab in quickTabs"
          :key="tab.key"
          type="button"
          class="quick-tab"
          role="tab"
          :title="(tab as { hint?: string }).hint ?? tab.label"
          :aria-selected="quick === tab.key"
          :class="{ on: quick === tab.key }"
          @click="quick = tab.key"
        >
          {{ tab.label }}<span class="qt-n">{{ tab.count }}</span>
        </button>
      </div>

      <div class="filter-bar">
        <el-select v-model="filters.status" multiple collapse-tags collapse-tags-tooltip clearable placeholder="状态（可多选）" style="width: 150px" @change="loadIssues">
          <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
        </el-select>
        <el-select v-model="filters.priority" style="width: 110px" clearable placeholder="优先级" @change="loadIssues">
          <el-option v-for="p in ISSUE_PRIORITIES" :key="p.value" :label="p.label" :value="p.value" />
        </el-select>
        <el-select v-model="filters.labelId" multiple collapse-tags collapse-tags-tooltip clearable filterable placeholder="标签（可多选）" style="width: 170px" @change="loadIssues">
          <el-option v-for="l in labelOptions" :key="String(l.id)" :label="l.projectLabel ? `${l.name}（${l.projectLabel}）` : l.name" :value="String(l.id)" />
          <template #empty><p class="picker-empty">还没有标签：项目负责人或管理员在 Issue 里打过一次标签后，就可以按标签筛选</p></template>
        </el-select>
        <el-select v-model="filters.source" style="width: 140px" clearable placeholder="来源" @change="loadIssues">
          <el-option v-for="s in SOURCES" :key="s.value" :label="s.label" :value="s.value" />
        </el-select>
        <UserPicker :model-value="filters.assigneeId" multiple placeholder="按负责人筛选（可多选）" width="210px" :project-id="projectId || undefined" @update:model-value="onAssigneeFilter" />
        <el-input v-model="filters.q" placeholder="搜索 #序号 或标题" clearable style="width: 200px" @input="onKeyword" @clear="loadIssues">
          <template #prefix><el-icon><Search /></el-icon></template>
        </el-input>
        <el-button size="small" :disabled="scope !== 'project'" :title="scope !== 'project' ? '视图是按项目保存的：切回「当前项目」后可以保存' : ''" @click="openSaveView">保存视图</el-button>
        <el-dropdown v-if="savedViews.length" @command="applySavedView">
          <el-button size="small">我的视图 ▾</el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item v-for="v in savedViews" :key="String(v.id)" :command="v">
                {{ v.name }}
                <el-button size="small" text type="danger" @click.stop="handleDeleteView(v)">删</el-button>
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <span class="spring" />
        <el-radio-group v-model="viewMode" size="small">
          <el-radio-button value="list">列表</el-radio-button>
          <el-radio-button value="board">看板</el-radio-button>
          <el-radio-button value="table">表格</el-radio-button>
        </el-radio-group>
      </div>

      <!-- 列表 / 表格 -->
      <el-table v-if="viewMode !== 'board'" :data="visibleIssues" v-loading="loading" border stripe empty-text="这里还没有 Issue">
        <el-table-column prop="identifier" label="#" width="70" />
        <el-table-column label="标题" min-width="240">
          <template #default="{ row }">
            <el-link type="primary" @click="openDetail(row)">{{ row.title }}</el-link>
            <div v-if="relationLine(row)" class="rel-line" :class="{ blocked: badgeOf(row).blockedBy.length }">{{ relationLine(row) }}</div>
          </template>
        </el-table-column>
        <el-table-column v-if="scope === 'all'" label="项目" width="120">
          <template #default="{ row }">{{ projectNameOf(row.projectId) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="优先级" width="90">
          <template #default="{ row }">
            <el-tag :type="priorityTagType(row.priority)" size="small">{{ priorityLabel(row.priority) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="负责人" width="150">
          <template #default="{ row }">
            <span v-if="row.assigneeName" class="assignee">
              <UserAvatar :name="names.nameOf(row.assigneeName)" :size="20" /><PersonName :username="row.assigneeName" />
            </span>
            <el-button v-else-if="canAssign" text type="primary" size="small" @click="openAssign(row)">指派</el-button>
            <el-button v-else-if="isMember" text type="primary" size="small" :loading="claimingId === String(row.id)" @click="quickClaim(row)">认领</el-button>
            <span v-else class="muted">未指派</span>
          </template>
        </el-table-column>
        <el-table-column label="标签" min-width="140">
          <template #default="{ row }">
            <el-tag v-for="l in row.labels" :key="l" size="small" style="margin-right: 4px">{{ l }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="创建人" width="110">
          <template #default="{ row }"><PersonName :username="row.reporter" /></template>
        </el-table-column>
        <el-table-column v-if="viewMode === 'table'" prop="description" label="描述" min-width="180" show-overflow-tooltip />
        <el-table-column v-if="viewMode === 'table'" label="创建时间" width="160">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <template #empty>
          <el-empty :image-size="80" :description="emptyText">
            <el-button v-if="!hasFilter" type="primary" :disabled="!canCreateNow" :title="createTitle" @click="openCreate">新建第一个 Issue</el-button>
            <el-button v-else @click="resetFilters">清空筛选</el-button>
          </el-empty>
        </template>
      </el-table>

      <!-- 看板 -->
      <div v-else class="board" v-loading="loading">
        <div v-for="s in statuses" :key="s.value" class="board-col">
          <div class="board-col-head">
            {{ s.label }}
            <el-tag size="small" type="info">{{ issuesOf(s.value).length }}</el-tag>
          </div>
          <div v-for="row in issuesOf(s.value)" :key="row.id" class="board-card" @click="openDetail(row)">
            <div class="board-card-title">#{{ row.identifier }} {{ row.title }}</div>
            <div v-if="row.parentId" class="rel-line">子任务 · 父任务 #{{ parentRef(row) }}</div>
            <div v-if="relationLine(row)" class="rel-line" :class="{ blocked: badgeOf(row).blockedBy.length }">{{ relationLine(row) }}</div>
            <div class="board-card-meta">
              <el-tag :type="priorityTagType(row.priority)" size="small">{{ priorityLabel(row.priority) }}</el-tag>
              <el-tag v-if="scope === 'all'" size="small" effect="plain">{{ projectNameOf(row.projectId) }}</el-tag>
              <span v-if="row.assigneeName" class="assignee">
                <UserAvatar :name="names.nameOf(row.assigneeName)" :size="16" /><PersonName :username="row.assigneeName" />
              </span>
              <span v-else class="muted">未指派</span>
            </div>
          </div>
          <div v-if="!issuesOf(s.value).length" class="board-empty">暂无</div>
        </div>
      </div>

      <!-- 保存视图 -->
      <el-dialog v-model="saveViewVisible" title="保存视图" width="min(420px, 100vw - 32px)" :close-on-click-modal="false">
        <el-form label-position="top">
          <el-form-item label="视图名">
            <el-input v-model="saveViewName" placeholder="如：我的待办" />
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="saveViewVisible = false">取消</el-button>
          <el-button type="primary" :loading="savingView" @click="handleSaveView">保存</el-button>
        </template>
      </el-dialog>

      <!-- 新建 Issue -->
      <el-dialog v-model="createVisible" title="新建 Issue" width="min(520px, 100vw - 32px)" :close-on-click-modal="false">
        <el-form label-position="top">
          <el-form-item label="标题">
            <el-input v-model="createForm.title" placeholder="issue 标题" />
          </el-form-item>
          <el-form-item label="描述（写 @用户名 可以提及成员，对方会收到通知）">
            <MentionTextarea v-model="createForm.description" :rows="3" :project-id="projectId || undefined" placeholder="可选：背景、复现步骤、验收标准" @submit="handleCreate" />
          </el-form-item>
          <div class="field-grid">
            <el-form-item label="优先级">
              <el-select v-model="createForm.priority" style="width: 100%">
                <el-option v-for="p in ISSUE_PRIORITIES" :key="p.value" :label="p.label" :value="p.value" />
              </el-select>
            </el-form-item>
            <!-- 最终轮 #20：建单时就能指定负责人（以前只有负责人 / 管理员看得到这一栏，成员只能建完再「认领」） -->
            <el-form-item label="负责人">
              <UserPicker v-model="createForm.assigneeId" placeholder="留空 = 暂不指派（成员可以自己认领）" :project-id="projectId || undefined" />
            </el-form-item>
          </div>
        </el-form>
        <template #footer>
          <el-button @click="createVisible = false">取消</el-button>
          <el-button type="primary" :loading="creating" @click="handleCreate">创建</el-button>
        </template>
      </el-dialog>

      <!-- 详情抽屉：宽度随窗口走，窄窗口不出屏（P32 / F21） -->
      <el-drawer v-model="detailVisible" size="min(560px, 100vw - 32px)" :title="`#${detail?.issue?.identifier ?? ''} ${detail?.issue?.title ?? ''}`">
        <template v-if="detail && perms">
          <el-alert v-if="!isMemberOf(detail.issue.projectId) && !authStore.isAdmin" type="info" :closable="false" show-icon class="mb"
            title="你不是这个项目的成员：可以查看，评论、认领、流转要先加入项目。" />

          <!-- 评审（最终轮 #10）：交付后停在「评审中」，评审人有明确的通过 / 驳回；不是评审人也能看到为什么不能评 -->
          <div v-if="detail.issue.status === 'in_review'" class="review-box" data-testid="review-box">
            <template v-if="perms.review.allowed">
              <span>智能体已交付，等你评审：</span>
              <el-button type="success" size="small" :loading="reviewing === 'approve'" data-testid="review-approve" @click="handleReview('approve')">通过</el-button>
              <el-button type="danger" plain size="small" :loading="reviewing === 'reject'" data-testid="review-reject" @click="handleReview('reject')">驳回</el-button>
              <span class="muted">通过 = 已完成；驳回要写原因，Issue 回到进行中。</span>
            </template>
            <span v-else class="muted">这条 Issue 在评审中。{{ perms.review.reason }}</span>
          </div>

          <el-form label-position="top">
            <div class="field-grid">
              <el-form-item label="状态">
                <el-select v-model="statusDraft" style="width: 100%" :disabled="!perms.transition.allowed" @change="handleStatus">
                  <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
                </el-select>
                <p v-if="!perms.transition.allowed" class="perm-note">{{ perms.transition.reason }}</p>
              </el-form-item>
              <el-form-item label="优先级">
                <el-select v-model="priorityDraft" style="width: 100%" :disabled="!perms.priority.allowed" @change="handlePriority">
                  <el-option v-for="p in ISSUE_PRIORITIES" :key="p.value" :label="p.label" :value="p.value" />
                </el-select>
                <p v-if="!perms.priority.allowed" class="perm-note">{{ perms.priority.reason }}</p>
              </el-form-item>
            </div>
            <el-form-item label="负责人">
              <div class="assign-row" :class="{ pulse: assignPulse }">
                <UserPicker
                  v-model="assigneeDraft"
                  :project-id="projectId || undefined"
                  :disabled="!perms.assign.allowed"
                  :placeholder="perms.assign.allowed ? '点击选择负责人' : (detail.issue.assigneeName ? '' : '未指派')"
                  width="240px"
                  @change="handleAssign"
                />
                <el-button v-if="perms.claim.allowed" type="primary" plain size="small" :loading="claiming" @click="handleClaim">认领</el-button>
                <span class="muted">{{ assignHint }}</span>
              </div>
            </el-form-item>
            <el-form-item label="标签">
              <el-select
                v-if="perms.labels.allowed"
                v-model="labelDraft"
                multiple
                filterable
                :loading="savingLabels"
                placeholder="选择标签（只有项目负责人和管理员可以改）"
                style="width: 100%"
                @change="handleSaveLabels"
              >
                <el-option v-for="l in detailLabels" :key="String(l.id)" :value="Number(l.id)" :label="l.name">
                  <span class="label-dot" :style="{ background: l.color || '#909399' }" />{{ l.name }}
                </el-option>
                <template #empty><p class="picker-empty">这个项目还没有标签</p></template>
              </el-select>
              <div v-else class="tags-line">
                <el-tag v-for="l in detail.issue.labels" :key="l" size="small" style="margin-right: 4px">{{ l }}</el-tag>
                <span v-if="!detail.issue.labels.length" class="muted">没有标签</span>
                <span v-else class="muted">· 标签由项目负责人和管理员维护</span>
              </div>
            </el-form-item>
            <el-form-item label="描述">
              <MentionTextarea v-model="descDraft" :rows="4" :project-id="projectId || undefined" :disabled="!perms.edit.allowed" submit-label="保存描述" @submit="handleSaveDesc" />
              <div class="inline-add">
                <el-button size="small" :disabled="!perms.edit.allowed" @click="handleSaveDesc">保存描述</el-button>
                <span v-if="!perms.edit.allowed" class="perm-note">{{ perms.edit.reason }}</span>
              </div>
            </el-form-item>
            <el-form-item label="创建人">
              <span class="assignee"><UserAvatar :name="names.nameOf(detail.issue.reporter)" :size="20" /><PersonName :username="detail.issue.reporter" /></span>
              <span class="muted" style="margin-left: 8px">创建于 {{ formatTime(detail.issue.createdAt) }}</span>
            </el-form-item>
          </el-form>

          <!-- 父任务（P31：子任务抽屉里能看到并点回父任务） -->
          <p v-if="parentInfo" class="parent-line">
            父任务：
            <el-link type="primary" @click="openParent">#{{ parentInfo.identifier }} {{ parentInfo.title }}</el-link>
          </p>

          <!-- 智能体任务：现在就交给智能体 + 这条 Issue 的任务（F19 / F17 / P24） -->
          <el-divider>智能体任务</el-divider>
          <IssueTaskPanel
            :project-id="detail.issue.projectId"
            :issue-id="detail.issue.id"
            :active="detailVisible"
            :can-dispatch="perms.dispatch.allowed"
            :dispatch-denied="perms.dispatch.reason"
            :agents="agents"
            :dispatch-request="dispatchRequest"
          />

          <el-divider>子任务</el-divider>
          <div v-for="c in children" :key="c.id" class="sub-row">
            <el-link type="primary" @click="openDetail(c)">#{{ c.identifier }} {{ c.title }}</el-link>
            <el-tag :type="statusTagType(c.status)" size="small">{{ statusLabel(c.status) }}</el-tag>
            <span v-if="c.assigneeName" class="muted"><PersonName :username="c.assigneeName" /></span>
          </div>
          <div class="inline-add">
            <el-input v-model="newSubtaskTitle" placeholder="子任务标题" :disabled="!perms.addSubtask.allowed" @keyup.enter="handleAddSubtask" />
            <el-button type="primary" plain :loading="addingSubtask" :disabled="!perms.addSubtask.allowed" @click="handleAddSubtask">添加</el-button>
          </div>
          <p v-if="!perms.addSubtask.allowed" class="perm-note">{{ perms.addSubtask.reason }}</p>

          <el-divider>依赖关系</el-divider>
          <p v-if="openBlockersOfDetail.length" class="section-hint warn-hint">
            这条 Issue 还有 {{ openBlockersOfDetail.length }} 个前置阻塞没完成，流转到进行中 / 评审中 / 已完成时会先提醒。
          </p>
          <div v-for="r in relations" :key="r.id" class="sub-row">
            <el-tag :type="relationTagType(r.kind)" size="small">{{ relationLabel(r.kind) }}</el-tag>
            <el-link type="primary" @click="openRelationTarget(r)">#{{ r.toIdentifier ?? r.toId }} {{ r.toTitle }}</el-link>
            <el-tag :type="statusTagType(r.toStatus)" size="small">{{ statusLabel(r.toStatus) }}</el-tag>
            <el-button size="small" type="danger" plain :disabled="!perms.relations.allowed" @click="handleRemoveRelation(r)">移除</el-button>
          </div>
          <div v-if="blockingOfDetail.length" class="sub-row">
            <el-tag type="warning" size="small">阻塞</el-tag>
            <span class="muted">这条 Issue 阻塞着</span>
            <el-link v-for="b in blockingOfDetail" :key="String(b.id)" type="primary" @click="openDetail(b)">#{{ b.identifier }} {{ b.title }}</el-link>
          </div>
          <div class="inline-add">
            <IssuePicker v-model="newRelationToId" :project-id="detail.issue.projectId" :exclude-id="detail.issue.id" />
            <el-select v-model="newRelationKind" style="width: 110px">
              <el-option label="阻塞于" value="blocked_by" />
              <el-option label="重复" value="duplicates" />
              <el-option label="相关" value="related" />
            </el-select>
            <el-button type="primary" plain :loading="addingRelation" :disabled="!newRelationToId || !perms.relations.allowed" @click="handleAddRelation">添加</el-button>
          </div>
          <p v-if="!perms.relations.allowed" class="perm-note">{{ perms.relations.reason }}</p>

          <el-divider>评论</el-divider>
          <div v-for="c in comments" :key="c.id" class="comment-row">
            <div class="comment-head">
              <UserAvatar :name="names.nameOf(c.author)" :size="22" />
              <b><PersonName :username="c.author" /></b>
              <span class="muted">{{ formatTime(c.createdAt) }}<template v-if="c.editedAt"> · 已编辑</template></span>
              <!-- 与后端口径一致：仅评论作者、项目负责人/管理员能删 -->
              <el-button v-if="isPrivileged || c.author === authStore.username" size="small" text type="danger" @click="handleDeleteComment(c)">删除</el-button>
            </div>
            <div class="comment-body">
              <template v-for="(part, idx) in splitIssueRefs(c.body)" :key="idx">
                <el-link v-if="part.type === 'issue'" type="primary" :underline="false" class="ref-link" @click="openByIdentifier(part.identifier)">#{{ part.identifier }}</el-link>
                <template v-else>{{ part.text }}</template>
              </template>
            </div>
          </div>
          <div class="inline-add comment-add">
            <p class="comment-add-label">评论：@成员会通知对方；只有 @智能体名才会唤醒智能体开新任务</p>
            <MentionTextarea
              v-model="newCommentBody"
              :rows="3"
              :project-id="projectId || undefined"
              :disabled="!perms.comment.allowed"
              placeholder="写评论：输入 @ 可以提及成员，写 #12 可以引用第 12 号 Issue"
              @submit="handleAddComment"
            />
            <el-button type="primary" plain :loading="addingComment" :disabled="!perms.comment.allowed || !newCommentBody.trim()" @click="handleAddComment">发表</el-button>
          </div>
          <div v-if="perms.comment.allowed" class="wake-row">
            <!-- P4 轮：el-dropdown 的 popper 在 el-drawer 里不显示（实测 4 种触发方式都没反应），
                 改为无浮层方案：点按钮展开/收起智能体 tag 行，点 tag 插入 @名字 -->
            <el-button size="small" text type="primary" @click="toggleWakePicker">@ 唤醒智能体</el-button>
            <template v-if="wakePickerOpen">
              <span class="muted">选一个（点击插入 @智能体名，会唤醒它开工）：</span>
              <el-tag v-for="a in wakeAgents" :key="String(a.id)" size="small" class="wake-agent-tag" @click="mentionAgent(a.name)">
                {{ a.name }}
              </el-tag>
              <span v-if="!wakeAgents.length" class="muted">没有可用智能体</span>
            </template>
            <span v-else-if="!wakeMentions.length" class="muted">评论里 @智能体名才会唤醒它开新任务；普通讨论不会触发</span>
            <el-tag v-for="n in wakeMentions" :key="n" size="small" type="warning" closable @close="removeMention(n)">
              @{{ n }} · 会唤醒智能体
            </el-tag>
          </div>
          <!-- 最终轮 #8：评论里 @ 了智能体，但这条 Issue 没有配「评论时唤醒」的规则——明说这次不会触发任务，并给两个出口 -->
          <el-alert v-if="wakeupNotice" type="warning" show-icon closable class="mb" data-testid="wakeup-notice" @close="wakeupNotice = null">
            <template #title>
              评论里 @ 了「{{ wakeupNotice.agentName }}」，但这条 Issue 没有配「评论时唤醒」的规则，这次不会触发任务。
            </template>
            <div class="wakeup-notice-actions">
              <el-button
                v-if="wakeupNotice.dispatchable && perms.dispatch.allowed"
                size="small"
                type="primary"
                data-testid="wakeup-notice-dispatch"
                @click="dispatchFromNotice"
              >现在就交给智能体</el-button>
              <el-button v-if="perms.wakeup.allowed" size="small" plain data-testid="wakeup-notice-rule" @click="addWakeupFromNotice">添加唤醒规则</el-button>
            </div>
          </el-alert>
          <p v-if="!perms.comment.allowed" class="perm-note">{{ perms.comment.reason }}</p>

          <el-divider>附件</el-divider>
          <div v-for="a in attachments" :key="a.id" class="sub-row">
            <a :href="attachmentDownloadUrl(a)" target="_blank">{{ a.name }}</a>
            <span class="muted">{{ formatSize(a.size) }}</span>
            <span class="muted"><PersonName :username="a.uploader" /></span>
            <el-button v-if="isPrivileged || a.uploader === authStore.username" size="small" type="danger" text @click="handleDeleteAttachment(a)">删除</el-button>
          </div>
          <div class="inline-add">
            <input ref="fileInput" type="file" style="display: none" :disabled="!perms.attachment.allowed" @change="handleFileChosen" />
            <el-button type="primary" plain :loading="uploading" :disabled="!perms.attachment.allowed" @click="pickFile">上传附件</el-button>
            <span v-if="!perms.attachment.allowed" class="perm-note">{{ perms.attachment.reason }}</span>
          </div>

          <el-divider>唤醒规则</el-divider>
          <p class="section-hint">满足条件时让智能体接手这个 issue：例如「明早 9 点检查进度」「有人评论就继续推进」。</p>
          <div v-for="w in wakeups" :key="String(w.id)" class="sub-row">
            <el-tag size="small">{{ wakeupKindLabel(w.kind) }}</el-tag>
            <span v-if="wakeupConditionText(w)" class="wakeup-cond">{{ wakeupConditionText(w) }}</span>
            <!-- 谁在跑、上次什么时候触发过：不然这条规则的效果对用户是个黑盒（2026-12-16 角色复测） -->
            <span v-if="w.agentId" class="muted">→ {{ agents.find(a => String(a.id) === String(w.agentId))?.name ?? '智能体' }}</span>
            <span v-else class="muted">→ 默认智能体</span>
            <span v-if="w.lastFiredAt" class="muted">上次触发 {{ formatTime(w.lastFiredAt) }}</span>
            <span v-if="w.instruction" class="muted ellipsis" :title="w.instruction">{{ w.instruction }}</span>
            <el-tag v-if="!w.active" size="small" type="info">已关闭</el-tag>
            <el-button size="small" text :disabled="!perms.wakeup.allowed" @click="openEditWakeup(w)">编辑</el-button>
            <el-button size="small" type="danger" text :disabled="!perms.wakeup.allowed" @click="handleDeleteWakeup(w)">删除</el-button>
          </div>
          <!-- 唤醒规则编辑（P2：之前只能删了重建） -->
          <el-dialog v-model="wakeupEditVisible" title="编辑唤醒规则" width="min(520px, 100vw - 32px)" :close-on-click-modal="false">
            <div class="wakeup-line">
              <el-select v-model="wakeupEdit.kind" style="width: 170px">
                <el-option v-for="k in WAKEUP_KINDS" :key="k.value" :value="k.value" :label="k.label" />
              </el-select>
              <el-select v-model="wakeupEdit.agentId" placeholder="交给哪个智能体（必选）" style="width: 250px">
                <el-option v-for="a in agents" :key="String(a.id)" :value="String(a.id)" :label="a.name" />
              </el-select>
            </div>
            <div class="wakeup-line">
              <el-date-picker
                v-if="wakeupEdit.kind === 'time_once'"
                v-model="wakeupEdit.at"
                type="datetime"
                value-format="X"
                placeholder="选择触发时间"
                style="width: 210px"
              />
              <el-select v-else-if="wakeupEdit.kind === 'time_periodic'" v-model="wakeupEdit.intervalSeconds" style="width: 210px">
                <el-option v-for="o in INTERVALS" :key="o.value" :label="o.label" :value="o.value" />
              </el-select>
              <template v-else-if="wakeupEdit.kind === 'other_issue_status'">
                <IssuePicker v-model="wakeupEdit.refIssueId" :project-id="detail.issue.projectId" :exclude-id="detail.issue.id" width="250px" placeholder="哪一个 issue" />
                <el-select v-model="wakeupEdit.refStatus" style="width: 130px">
                  <el-option v-for="s in statuses" :key="s.value" :label="`变为${s.label}`" :value="s.value" />
                </el-select>
              </template>
              <el-select v-else-if="wakeupEdit.kind === 'field_change'" v-model="wakeupEdit.refStatus" style="width: 210px">
                <el-option v-for="s in statuses" :key="s.value" :label="`状态变为${s.label}`" :value="s.value" />
              </el-select>
              <span v-else class="muted">{{ WAKEUP_KINDS.find(k => k.value === wakeupEdit.kind)?.hint }}</span>
            </div>
            <!-- P8 修复（2026-12-22）：这个框是「唤醒规则的任务说明」，不是评论——m2 体验轮把方案决策
                 「确认 A」填进这里发出空评论。说清楚它是什么，决策回复请用上面的评论框。 -->
            <p class="wakeup-edit-hint">这是唤醒规则给智能体的任务说明（不是评论）。回复方案决策（确认 A / 驳回 / 追问）请写在上面的评论框里。</p>
            <el-input v-model="wakeupEdit.instruction" type="textarea" :rows="2"
              placeholder="唤醒后让智能体做什么（建议写清楚，例如：检查依赖的 issue 是否已完成，完成了就开始开发）" />
            <template #footer>
              <el-button @click="wakeupEditVisible = false">取消</el-button>
              <el-button type="primary" :loading="wakeupEditSaving" :disabled="!wakeupEdit.agentId" @click="handleSaveWakeup">保存</el-button>
            </template>
          </el-dialog>
          <div class="wakeup-form">
            <div class="wakeup-line">
              <el-select v-model="newWakeup.kind" style="width: 170px">
                <el-option v-for="k in WAKEUP_KINDS" :key="k.value" :value="k.value" :label="k.label" />
              </el-select>
              <!-- 智能体必选（2026-12-16 角色复测：留空=默认在后端没有默认解析，触发时只会生成死任务） -->
              <el-select v-model="newWakeup.agentId" placeholder="交给哪个智能体（必选）" style="width: 250px">
                <el-option v-for="a in agents" :key="String(a.id)" :value="String(a.id)" :label="a.name" />
              </el-select>
            </div>
            <div class="wakeup-line">
              <el-date-picker
                v-if="newWakeup.kind === 'time_once'"
                v-model="newWakeup.at"
                type="datetime"
                value-format="X"
                placeholder="选择触发时间"
                style="width: 210px"
              />
              <el-select v-else-if="newWakeup.kind === 'time_periodic'" v-model="newWakeup.intervalSeconds" style="width: 210px">
                <el-option v-for="o in INTERVALS" :key="o.value" :label="o.label" :value="o.value" />
              </el-select>
              <template v-else-if="newWakeup.kind === 'other_issue_status'">
                <IssuePicker v-model="newWakeup.refIssueId" :project-id="detail.issue.projectId" :exclude-id="detail.issue.id" width="250px" placeholder="哪一个 issue" />
                <el-select v-model="newWakeup.refStatus" style="width: 130px">
                  <el-option v-for="s in statuses" :key="s.value" :label="`变为${s.label}`" :value="s.value" />
                </el-select>
              </template>
              <el-select v-else-if="newWakeup.kind === 'field_change'" v-model="newWakeup.refStatus" style="width: 210px">
                <el-option v-for="s in statuses" :key="s.value" :label="`状态变为${s.label}`" :value="s.value" />
              </el-select>
              <span v-else class="muted">{{ WAKEUP_KINDS.find(k => k.value === newWakeup.kind)?.hint }}</span>
            </div>
            <el-input
              v-model="newWakeup.instruction"
              type="textarea"
              :rows="2"
              :disabled="!perms.wakeup.allowed"
              placeholder="唤醒后让智能体做什么（建议写清楚，例如：检查依赖的 issue 是否已完成，完成了就开始开发）"
            />
            <div class="inline-add" style="margin-top: 8px">
              <el-button type="primary" plain :loading="addingWakeup" :disabled="!wakeupReady || !perms.wakeup.allowed" @click="handleAddWakeup">添加</el-button>
              <span v-if="!perms.wakeup.allowed" class="perm-note">{{ perms.wakeup.reason }}</span>
            </div>
          </div>

          <el-divider>时间线</el-divider>
          <el-timeline>
            <el-timeline-item v-for="e in detail.events" :key="e.id" :timestamp="formatTime(e.createdAt)">
              {{ eventText(e) }}
            </el-timeline-item>
          </el-timeline>
        </template>
      </el-drawer>

      <!-- 自定义列管理 -->
      <el-dialog v-model="columnsVisible" title="自定义列" width="min(560px, 100vw - 32px)" :close-on-click-modal="false">
        <el-table :data="columnDefs" border size="small" empty-text="还没有自定义列">
          <el-table-column prop="name" label="列名" min-width="120" />
          <el-table-column label="类型" width="90">
            <template #default="{ row }">{{ ({ text: '文本', select: '下拉', number: '数字' } as Record<string, string>)[row.type as string] ?? row.type }}</template>
          </el-table-column>
          <el-table-column prop="options" label="选项" min-width="140" />
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button size="small" type="danger" plain @click="handleDeleteColumn(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="inline-add" style="margin-top: 12px">
          <el-input v-model="newColumn.name" placeholder="列名" style="width: 140px" />
          <el-select v-model="newColumn.type" style="width: 110px">
            <el-option label="文本" value="text" />
            <el-option label="下拉" value="select" />
            <el-option label="数字" value="number" />
          </el-select>
          <el-input v-model="newColumn.options" placeholder="选项，逗号分隔（下拉类型用）" style="width: 220px" />
          <el-button type="primary" plain @click="handleCreateColumn">添加</el-button>
        </div>
      </el-dialog>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onActivated, onMounted, reactive, ref } from 'vue'
import { useRoute, type LocationQueryRaw } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Search } from '@element-plus/icons-vue'
import {
  issueApi, viewApi,
  type TeamIssue, type ColumnDef, type IssueRelation, type IssueComment, type IssueAttachment, type TeamLabel, type SavedView, type IssueEvent,
  type IssueServerPermissions,
} from '@/api/issue'
import { agentApi, type AgentItem } from '@/api/agent'
import { teamApi, type TeamProject } from '@/api/team'
import { teamOpsApi } from '@/api/team-ops'
import { notifyApiError } from '@/api/apiError'
import { useAuthStore } from '@/stores/auth'
import { useTeamProject } from '@/composables/useTeamProject'
import { useCreateHandoff } from '@/composables/useShell'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'
import TeamProjectSelect from '@/components/team/TeamProjectSelect.vue'
import NoTeamProject from '@/components/team/NoTeamProject.vue'
import UserPicker from '@/components/team/UserPicker.vue'
import IssuePicker from '@/components/team/IssuePicker.vue'
import UserAvatar from '@/components/team/UserAvatar.vue'
import PersonName from '@/components/team/PersonName.vue'
import MentionTextarea from '@/components/team/MentionTextarea.vue'
import IssueTaskPanel from '@/components/team/IssueTaskPanel.vue'
import {
  emptyFilters, filtersFromQuery, filtersToQuery, hasAnyFilter, matchesClientFilters, parseFilters,
  serializeFilters, stripFilterQuery, toServerParams, type IssueFilterState,
} from './issueFilters'
import { issuePermissions, withServerPermissions, type Actor, type IssuePermissions } from './issuePermissions'
import {
  badgeText, blockConfirmCopy, incomingRelations, needsBlockConfirm, openBlockers, relationBadges,
} from './issueRelations'
import {
  ISSUE_PRIORITIES, ISSUE_STATUSES, issueEventText, priorityLabel, priorityTagType, splitIssueRefs, statusLabel, statusTagType,
} from './issueText'
import { wakeupKindLabel, WAKEUP_KINDS as wakeupKinds } from './wakeupText'
import { usePeopleNames } from './usePeopleNames'

/**
 * Issues（v7.0 体验补全 + 2026-12 试用修复）：
 * - 团队项目来自全站共享的 stores/team（页头下拉与侧栏切换器是同一份状态）
 * - 筛选支持多选（状态 / 负责人 / 标签），写进地址栏，刷新后保持；可以切到「我加入的全部项目」
 * - 抽屉里的每个操作按权限显示或置灰并说明原因（issuePermissions.ts），不再点了才报错
 * - 成员可以认领没人负责的 Issue、评论（多行、@ 提示）、把 Issue 交给智能体；标签只给项目负责人 / 管理员
 * - 被阻塞的 Issue 往前流转前先确认；列表和看板上看得出被谁阻塞、阻塞了谁、父子关系
 * - 姓名只用来显示：是不是我、是不是负责人一律比用户名
 */
const route = useRoute()
const authStore = useAuthStore()
const names = usePeopleNames()

const { store: teamStore, projectId, project, ready } = useTeamProject(onProjectChange, { manual: true })

// ── 身份与权限 ──
/** 能管理当前项目的人 = 管理员或项目负责人（与后端对指派/优先级/小队的口径一致） */
const isPrivileged = computed(() => teamStore.canManage)
/** 建单、评论要求是已批准的项目成员（管理员不算自动成员） */
const isMember = computed(() => teamStore.isMember)
const canAssign = computed(() => isPrivileged.value && !!projectId.value)
const canCreate = computed(() => !!projectId.value && isMember.value)

const statuses = ISSUE_STATUSES
/** 证据来源（技术债迁移时的三类出处） */
const SOURCES = [
  { value: 'log', label: '日志' }, { value: 'arch_rule', label: '架构规则' }, { value: 'arch_ai', label: '架构 AI' },
]
const INTERVALS = [
  { value: 3600, label: '每小时' }, { value: 21600, label: '每 6 小时' }, { value: 86400, label: '每天' }, { value: 604800, label: '每周' },
]

// ── 范围与筛选 ──
const scope = ref<'project' | 'all'>('project')
/** 我已批准加入的团队项目（范围切到「全部」时按它逐个取） */
const joinedProjects = ref<TeamProject[]>([])
const filters = reactive<IssueFilterState>(emptyFilters())
const issues = ref<TeamIssue[]>([])
const loading = ref(false)
const viewMode = ref<'list' | 'board' | 'table'>('list')
const quick = ref<'all' | 'mine' | 'unassigned'>('all')

/** 多选维度下发给服务端的参数；全部项目模式下每个项目各取一次 */
const labelCache = reactive(new Map<string, TeamLabel[]>())

async function labelsOf(pid: string): Promise<TeamLabel[]> {
  const hit = labelCache.get(pid)
  if (hit) return hit
  try {
    const rows = await issueApi.labels(pid)
    if (pid === projectId.value || scope.value === 'all') labelCache.set(pid, rows)
    return rows
  } catch {
    return []
  }
}

/** 下拉里的标签选项：全部项目模式下带上所属项目名（不同项目可能有同名标签） */
const labelOptions = computed<Array<TeamLabel & { projectLabel?: string }>>(() => {
  if (scope.value !== 'all') return labelCache.get(projectId.value) ?? []
  const out: Array<TeamLabel & { projectLabel?: string }> = []
  for (const p of joinedProjects.value) {
    for (const l of labelCache.get(p.id) ?? []) out.push({ ...l, projectLabel: projectNameOf(p.id) })
  }
  return out
})

/** 多选标签筛选用：标签 id → 名称（标签 id 在全库唯一，可以跨项目合并） */
const labelNameById = computed(() => {
  const m: Record<string, string> = {}
  for (const list of labelCache.values()) for (const l of list) m[String(l.id)] = l.name
  return m
})

const projectNameOf = (pid: string) => teamStore.projects.find(p => p.id === pid)?.name ?? '其它项目'

async function loadJoinedProjects() {
  try {
    const mine = await teamApi.listMyMemberships()
    const approved = new Set(mine.filter(m => m.status === 'APPROVED').map(m => m.projectId))
    joinedProjects.value = teamStore.projects.filter(p => approved.has(p.id))
    // 各项目里我的角色：全部项目模式下，别的项目里的 Issue 按我在那个项目的身份判权限
    for (const m of mine) {
      if (m.status === 'APPROVED') membershipByProject.set(m.projectId, m.role)
    }
  } catch {
    joinedProjects.value = []
  }
}

const canCreateNow = computed(() => canCreate.value && scope.value === 'project')
const createTitle = computed(() => {
  if (!projectId.value) return '请先选择团队项目'
  if (scope.value !== 'project') return '切回「当前项目」后就可以新建 Issue'
  if (!isMember.value) return '仅项目成员可建单——到「团队项目」页申请加入'
  return '新建一个 issue'
})

// 命令面板 / 首页的「新建 Issue」：项目清单就绪后再弹新建对话框（当前不能建单时说明原因）
useCreateHandoff('/team/issues', openCreate, {
  when: ready,
  allowed: () => canCreateNow.value,
  denied: () => ElMessage.info(createTitle.value),
})

/** 比的是用户名（assigneeName 的值就是账号名，不是姓名） */
function isMine(i: TeamIssue) {
  if (i.assigneeName) return i.assigneeName === authStore.username
  return !i.assigneeId && i.reporter === authStore.username
}

/** 服务端过滤之后，多选维度在已加载的列表上再过滤一遍 */
const filteredIssues = computed(() => issues.value.filter(i => matchesClientFilters(i, filters, labelNameById.value)))
const visibleIssues = computed(() => {
  if (quick.value === 'mine') return filteredIssues.value.filter(isMine)
  if (quick.value === 'unassigned') return filteredIssues.value.filter(i => i.assigneeId == null)
  return filteredIssues.value
})

const quickTabs = computed(() => [
  { key: 'all' as const, label: '全部', count: filteredIssues.value.length,
    hint: '所有 Issue（含已完成的）' },
  { key: 'mine' as const, label: '我负责的', count: filteredIssues.value.filter(isMine).length,
    hint: '指派给我的，或我创建且还没人认领的' },
  { key: 'unassigned' as const, label: '未指派', count: filteredIssues.value.filter(i => i.assigneeId == null).length,
    hint: '还没有负责人（你自己创建的单也在里面，点「认领」接手）' },
])

const hasFilter = computed(() => hasAnyFilter(filters))
const emptyText = computed(() => {
  if (hasFilter.value) return '没有符合条件的 Issue'
  if (scope.value === 'all') return '你加入的项目里还没有 Issue'
  return '这个项目还没有 Issue'
})

// ── 关系索引：列表 / 看板上的「被谁阻塞、阻塞了谁、父子」（P30）──
// 依赖接口只按单条 Issue 给，列表要看出关系只能逐条取；只取未完成的、最多 200 条、同时 4 个请求
const RELATION_CAP = 200
const relationsByIssue = reactive(new Map<string, IssueRelation[]>())
const incoming = computed(() => incomingRelations(relationsByIssue))
let relSeq = 0

const keyOf = (i: { projectId: string; id: number | string }) => `${i.projectId}:${i.id}`

function badgeOf(i: TeamIssue) {
  return relationBadges(
    i,
    relationsByIssue.get(keyOf(i)) ?? [],
    incoming.value.get(String(i.id)) ?? [],
    id => issueById.value.get(String(id)),
  )
}

const issueById = computed(() => {
  const m = new Map<string, TeamIssue>()
  for (const i of issues.value) m.set(String(i.id), i)
  return m
})

/** 卡片 / 列表行上的一行关系小字：「被 #3 阻塞 · 阻塞 #8」 */
function relationLine(i: TeamIssue): string {
  const t = badgeText(badgeOf(i))
  return [t.blocked, t.blocking].filter(Boolean).join(' · ')
}

function parentRef(i: TeamIssue): string {
  const parent = issueById.value.get(String(i.parentId))
  return String(parent?.identifier ?? i.parentId)
}

async function loadRelationsIndex() {
  const my = ++relSeq
  relationsByIssue.clear()
  const queue = filteredIssues.value.filter(i => i.status !== 'done').slice(0, RELATION_CAP)
  const worker = async () => {
    while (queue.length) {
      const next = queue.shift()
      if (!next || my !== relSeq) return
      try {
        const rows = await issueApi.relations(next.projectId, next.id)
        if (my === relSeq) relationsByIssue.set(keyOf(next), rows ?? [])
      } catch { /* 这一条取不到就不标关系 */ }
    }
  }
  await Promise.all([worker(), worker(), worker(), worker()])
}

async function refreshRelationsOf(issue: { projectId: string; id: number | string }) {
  try {
    const rows = await issueApi.relations(issue.projectId, issue.id)
    relationsByIssue.set(keyOf(issue), rows ?? [])
  } catch { /* ignore */ }
}

// ── 列表加载 ──
/** 列表请求序号：同一项目里后发起的请求也必须有先来后到——先发出去的旧请求（比如搜索里带着旧关键字的）回来得晚，不能再覆盖新结果 */
let loadSeq = 0

async function loadIssues() {
  if (!projectId.value) {
    issues.value = []
    return
  }
  const seq = ++loadSeq
  const pid = projectId.value
  loading.value = true
  const targets = scope.value === 'all'
    ? [pid, ...joinedProjects.value.map(p => p.id).filter(id => id !== pid)]
    : [pid]
  const params = toServerParams(filters)
  let applied = false
  try {
    const results = await Promise.all(targets.map(id => issueApi.list(id, params).catch(() => [] as TeamIssue[])))
    // 切换项目后到达的过期响应、或者同一项目里被更新请求超过的旧响应，直接丢弃
    if (seq !== loadSeq || pid !== projectId.value) return
    issues.value = results.flat()
    applied = true
  } catch {
    if (seq === loadSeq && pid === projectId.value) ElMessage.error('加载 Issue 列表失败')
  } finally {
    if (seq === loadSeq && pid === projectId.value) loading.value = false
  }
  if (!applied) return
  names.ensure(issues.value.flatMap(i => [i.assigneeName, i.reporter]).filter((x): x is string => Boolean(x)))
  loadRelationsIndex()
  writeUrl()
}

let keywordTimer: ReturnType<typeof setTimeout> | null = null
function onKeyword() {
  if (keywordTimer) clearTimeout(keywordTimer)
  keywordTimer = setTimeout(() => loadIssues(), 250)
}

function onAssigneeFilter(v: string | null | string[]) {
  filters.assigneeId = Array.isArray(v) ? v : (v ? [v] : [])
  loadIssues()
}

/** 筛选写进地址栏：刷新、把链接发给别人都能还原 */
function writeUrl() {
  const next: Record<string, LocationQueryRaw[keyof LocationQueryRaw]> = {
    ...stripFilterQuery(route.query) as LocationQueryRaw,
    ...filtersToQuery(filters),
  }
  if (scope.value === 'all') next.scope = 'all'
  else delete next.scope
  // 筛选写进地址栏只为了「刷新还原 / 当书签发给别人」；这里用 history.replaceState 而不是 router.replace——
  // 路由器的 router-view 以 fullPath 为 key，每次 query 变化都会把整个页面重挂载一遍，重挂载时读到的
  // route.query 还可能停在导航半路，把旧筛选又灌回来（搜索清空后列表回跳、输入框回跳就是它）
  const qs = buildQueryString(next)
  const target = route.path + (qs ? '?' + qs : '')
  // route.fullPath 跟不上 replaceState 改过的地址（路由器不知道我们直接动了历史），跟浏览器真实地址比
  if (target === location.pathname + location.search) return
  window.history.replaceState(window.history.state, '', target)
}

/** LocationQueryRaw 里的值可能是字符串、数组或 null：转成 URL 查询串（数组多值，null 跳过） */
function buildQueryString(query: Record<string, unknown>): string {
  const parts: string[] = []
  for (const [key, value] of Object.entries(query)) {
    if (value == null || value === '') continue
    if (Array.isArray(value)) {
      for (const v of value) {
        if (v != null && v !== '') parts.push(encodeURIComponent(key) + '=' + encodeURIComponent(String(v)))
      }
    } else {
      parts.push(encodeURIComponent(key) + '=' + encodeURIComponent(String(value)))
    }
  }
  return parts.join('&')
}

async function onScopeChange() {
  labelCache.delete(projectId.value)
  if (scope.value === 'all') {
    await Promise.all(joinedProjects.value.map(p => labelsOf(p.id)))
  } else {
    await labelsOf(projectId.value)
  }
  quick.value = 'all'
  await loadIssues()
}

function resetFilters() {
  Object.assign(filters, emptyFilters())
  quick.value = 'all'
  loadIssues()
}

async function loadLabelsAndViews() {
  try {
    if (projectId.value) await labelsOf(projectId.value)
    savedViews.value = await viewApi.list()
  } catch {
    /* 非关键面板 */
  }
}

/** 换了团队项目：清空筛选重新加载（被缓存的实例回到前台时才会执行，见 useTeamProject） */
function onProjectChange() {
  quick.value = 'all'
  Object.assign(filters, emptyFilters())
  scope.value = 'project'
  detailVisible.value = false
  stopDetailPolling()
  labelCache.clear()
  loadIssues()
  loadLabelsAndViews()
  loadJoinedProjects()
}

/** 首页「我负责的 issue」点过来：落地打开那条的详情 */
function consumeOpenIssue() {
  const id = teamStore.consumeOpenIssue()
  if (id && projectId.value) openDetail({ id, projectId: projectId.value })
}

/** 从缓存回到前台（keep-alive）：接住首页带来的「打开某条 issue」 */
function onFront() {
  consumeOpenIssue()
}
onActivated(onFront)

function issuesOf(status: string) {
  return visibleIssues.value.filter(i => i.status === status)
}

// ── 保存视图 ──
const savedViews = ref<SavedView[]>([])
const saveViewVisible = ref(false)
const saveViewName = ref('')
const savingView = ref(false)

function openSaveView() {
  saveViewName.value = ''
  saveViewVisible.value = true
}

async function handleSaveView() {
  if (!saveViewName.value.trim()) {
    ElMessage.warning('请输入视图名')
    return
  }
  savingView.value = true
  try {
    await viewApi.create(saveViewName.value.trim(), serializeFilters(filters, projectId.value))
    ElMessage.success('视图已保存')
    saveViewVisible.value = false
    await loadLabelsAndViews()
  } catch (err: unknown) {
    notifyApiError(err, '保存失败')
  } finally {
    savingView.value = false
  }
}

async function applySavedView(view: SavedView) {
  let raw: Record<string, unknown> | null = null
  try {
    raw = JSON.parse(view.filters || '{}') as Record<string, unknown>
  } catch {
    raw = null
  }
  const parsed = parseFilters(view.filters)
  if (!raw || !parsed) {
    ElMessage.error('视图数据非法')
    return
  }
  const owner = typeof raw.projectId === 'string' ? raw.projectId : ''
  if (owner && owner !== projectId.value) {
    if (!teamStore.projects.some(p => p.id === owner)) {
      ElMessage.warning('这个视图对应的项目你已不可见')
      return
    }
    teamStore.setCurrent(owner)
  }
  scope.value = 'project'
  Object.assign(filters, parsed)
  await loadIssues()
  ElMessage.success(`已应用视图「${view.name}」`)
}

async function handleDeleteView(view: SavedView) {
  try {
    await viewApi.remove(view.id)
    savedViews.value = await viewApi.list()
  } catch (err: unknown) {
    notifyApiError(err, '删除失败')
  }
}

// ── 新建 ──
const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({ title: '', description: '', priority: 'medium', assigneeId: null as string | null })

function openCreate() {
  createForm.title = ''
  createForm.description = ''
  createForm.priority = 'medium'
  createForm.assigneeId = null
  createVisible.value = true
}

async function handleCreate() {
  if (!createForm.title.trim()) {
    ElMessage.warning('请输入标题')
    return
  }
  creating.value = true
  try {
    await issueApi.create(projectId.value, {
      title: createForm.title.trim(),
      description: createForm.description,
      priority: createForm.priority,
      assigneeId: createForm.assigneeId ? Number(createForm.assigneeId) : undefined,
    })
    ElMessage.success('已创建')
    createVisible.value = false
    await loadIssues()
  } catch (err: unknown) {
    notifyApiError(err, '创建失败')
  } finally {
    creating.value = false
  }
}

// ── 详情抽屉 ──
const detailVisible = ref(false)
const detail = ref<{
  issue: TeamIssue
  properties: unknown[]
  events: IssueEvent[]
  /** 后端给的「这个人在这条 Issue 上能改什么」（最终轮 #10）；老后端没有 */
  permissions?: IssueServerPermissions
} | null>(null)
const statusDraft = ref('')
const priorityDraft = ref('')
const descDraft = ref('')
const assigneeDraft = ref<string | null>(null)
const labelDraft = ref<number[]>([])
const savingLabels = ref(false)
const assignPulse = ref(false)
let assignPulseTimer: ReturnType<typeof setTimeout> | null = null
const parentInfo = ref<{ id: number | string; identifier: number | string; title: string } | null>(null)

const children = ref<TeamIssue[]>([])
const relations = ref<IssueRelation[]>([])
const newSubtaskTitle = ref('')
const addingSubtask = ref(false)
const newRelationToId = ref<string | null>(null)
const newRelationKind = ref('blocked_by')
const addingRelation = ref(false)

const comments = ref<IssueComment[]>([])
const newCommentBody = ref('')
const addingComment = ref(false)
const attachments = ref<IssueAttachment[]>([])
const claiming = ref(false)
const claimingId = ref<string | null>(null)

// P0-4：只有评论里 @提及智能体名才会唤醒它——「@ 唤醒智能体」按钮列出团队智能体，选中后在正文插入 @名字，
// 以可叉掉的 chip 呈现；叉掉 chip 即从正文移除该 @（后端按 @名字 判定，文本与 chip 同步）。
const wakeAgents = ref<AgentItem[]>([])
const wakeMentions = ref<string[]>([])
const wakePickerOpen = ref(false)

async function loadWakeAgents() {
  try {
    wakeAgents.value = await agentApi.list()
  } catch {
    wakeAgents.value = []
  }
}

function toggleWakePicker() {
  wakePickerOpen.value = !wakePickerOpen.value
  if (wakePickerOpen.value && !wakeAgents.value.length) {
    loadWakeAgents()
  }
}

function mentionAgent(name: string) {
  if (wakeMentions.value.includes(name)) return
  wakeMentions.value = [...wakeMentions.value, name]
  const current = newCommentBody.value.trim()
  newCommentBody.value = (current ? current + ' ' : '') + '@' + name
  wakePickerOpen.value = false
}

function removeMention(name: string) {
  wakeMentions.value = wakeMentions.value.filter(n => n !== name)
  const escaped = name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  newCommentBody.value = newCommentBody.value
    .replace(new RegExp('@' + escaped + '\\s?', 'g'), '')
    .trimEnd()
}

/** 抽屉里那条 Issue 所属的项目我能不能管：全部项目模式下可能不是当前项目 */
const isMemberOf = (pid: string) => pid === projectId.value
  ? isMember.value
  : joinedProjects.value.some(p => p.id === pid)

const actor = computed<Actor>(() => ({
  username: authStore.username,
  isMember: detail.value ? isMemberOf(detail.value.issue.projectId) : isMember.value,
  canManage: detail.value ? (authStore.isAdmin || canManageOf(detail.value.issue.projectId)) : teamStore.canManage,
  isAdmin: authStore.isAdmin,
}))

/** 其它项目的「我是负责人」：成员身份表里能看到 */
const membershipByProject = reactive(new Map<string, string>())
function canManageOf(pid: string): boolean {
  return pid === projectId.value
    ? teamStore.canManage
    : membershipByProject.get(pid) === 'LEAD'
}

// 本地判断 + 后端 detail 给的权限（最终轮 #10）：后端说了算，下拉为什么不能改也用它给的那句话
const perms = computed<IssuePermissions | null>(() => detail.value
  ? withServerPermissions(issuePermissions(detail.value.issue, actor.value), detail.value.permissions)
  : null)

// ── 评审（最终轮 #10）：停在「评审中」的 Issue 给评审人明确的「通过 / 驳回」──
const reviewing = ref<'approve' | 'reject' | null>(null)

async function handleReview(action: 'approve' | 'reject') {
  if (!detail.value || !perms.value?.review.allowed || reviewing.value) return
  let comment = ''
  if (action === 'reject') {
    try {
      const { value } = await ElMessageBox.prompt('请写明驳回原因，处理的人照着改：', '驳回这次交付', {
        inputType: 'textarea',
        inputPlaceholder: '例如：边界值 2.5 没有拦截，接口直接返回了 200',
        confirmButtonText: '驳回',
        cancelButtonText: '再想想',
        inputValidator: (text: string) => (text.trim() ? true : '驳回必须写原因'),
      })
      comment = value.trim()
    } catch {
      return
    }
  }
  reviewing.value = action
  try {
    await issueApi.review(detail.value.issue.projectId, detail.value.issue.id, { action, comment })
    ElMessage.success(action === 'approve' ? '评审通过，Issue 已完成' : '已驳回，Issue 回到进行中，原因已写在评论里')
    await openDetail(detail.value.issue)
    await loadIssues()
  } catch (err: unknown) {
    notifyApiError(err, action === 'approve' ? '评审通过失败' : '驳回失败')
  } finally {
    reviewing.value = null
  }
}

const assignHint = computed(() => {
  if (!perms.value || !detail.value) return ''
  if (perms.value.assign.allowed) return detail.value.issue.assigneeId ? '修改后立即生效' : '指派后对方会收到通知'
  if (perms.value.claim.allowed) return '没人负责的 Issue，项目成员可以自己点「认领」'
  return perms.value.assign.reason
})

const detailLabels = computed(() => labelCache.get(detail.value?.issue.projectId ?? '') ?? [])
const openBlockersOfDetail = computed(() => openBlockers(relations.value))
const blockingOfDetail = computed(() => {
  if (!detail.value) return []
  const out: TeamIssue[] = []
  for (const inc of incoming.value.get(String(detail.value.issue.id)) ?? []) {
    if (inc.kind !== 'blocked_by') continue
    const other = issueById.value.get(String(inc.fromId))
    if (other && other.status !== 'done') out.push(other)
  }
  return out
})

async function openDetail(issue: { id: number | string; projectId: string }) {
  try {
    const d = await issueApi.detail(issue.projectId, Number(issue.id))
    detail.value = d
    statusDraft.value = d.issue.status
    priorityDraft.value = d.issue.priority
    descDraft.value = d.issue.description
    assigneeDraft.value = d.issue.assigneeId != null ? String(d.issue.assigneeId) : null
    detailVisible.value = true
    if (!agents.value.length) agents.value = await agentApi.list().catch(() => [])
    await labelsOf(issue.projectId)
    const labelRows = labelCache.get(issue.projectId) ?? []
    labelDraft.value = labelRows.filter(l => (d.issue.labels ?? []).includes(l.name)).map(l => Number(l.id))
    await Promise.all([reloadChildrenAndRelations(), resolveEventNames(d.events), loadParent(d.issue)])
    // 姓名一次查齐：负责人、创建人、评论作者、子任务负责人、附件上传人
    names.ensure(
      [d.issue.assigneeName, d.issue.reporter, ...comments.value.map(c => c.author),
        ...children.value.map(c => c.assigneeName), ...attachments.value.map(a => a.uploader)].filter((x): x is string => Boolean(x)),
      [d.issue.assigneeId],
    )
    // 拍板 3（2026-12-18）：抽屉轻量轮询——之前挂着不刷新，链跑了 3 个 run 它还显示「还没有交给过智能体」
    startDetailPolling(issue)
  } catch (err: unknown) {
    notifyApiError(err, '加载详情失败')
  }
}

/** 抽屉打开期间每 15 秒轻量刷新详情（评论/时间线/任务区）；关闭即停。 */
let detailPollTimer: ReturnType<typeof setInterval> | null = null

function startDetailPolling(issue: { id: number | string; projectId: string }) {
  stopDetailPolling()
  detailPollTimer = setInterval(async () => {
    if (!detailVisible.value || !detail.value) {
      stopDetailPolling()
      return
    }
    try {
      const d = await issueApi.detail(issue.projectId, Number(issue.id))
      detail.value = d
      statusDraft.value = d.issue.status
      priorityDraft.value = d.issue.priority
      assigneeDraft.value = d.issue.assigneeId != null ? String(d.issue.assigneeId) : null
      await Promise.allSettled([reloadChildrenAndRelations(), resolveEventNames(d.events)])
    } catch {
      // 轮询失败静默：下个周期再试，不打扰阅读
    }
  }, 15000)
}

function stopDetailPolling() {
  if (detailPollTimer) {
    clearInterval(detailPollTimer)
    detailPollTimer = null
  }
}

/** 列表里「指派」：打开详情并高亮负责人一栏 */
function openAssign(row: TeamIssue) {
  openDetail(row)
  assignPulse.value = true
  if (assignPulseTimer) clearTimeout(assignPulseTimer)
  assignPulseTimer = setTimeout(() => { assignPulse.value = false }, 2600)
}

async function reloadChildrenAndRelations() {
  const target = detail.value
  if (!target) return
  const pid = target.issue.projectId
  const iid = target.issue.id
  // 各面板互不拖累：一个接口失败不该让其它面板也空掉。时间线也一起刷新（发完评论立刻能看到）
  const [c, r, cm, at, wk, ev] = await Promise.allSettled([
    issueApi.children(pid, iid),
    issueApi.relations(pid, iid),
    issueApi.comments(pid, iid),
    issueApi.attachments(pid, iid),
    teamOpsApi.listWakeups(pid, iid),
    issueApi.detail(pid, iid),
  ])
  // 等接口的时候用户点开了另一条 Issue：这批是上一条的，丢弃
  if (detail.value !== target) return
  const ok = <T,>(result: PromiseSettledResult<T[]>, fallback: T[]) =>
    result.status === 'fulfilled' ? result.value : fallback
  children.value = ok(c, [])
  relations.value = ok(r, [])
  comments.value = ok(cm, [])
  attachments.value = ok(at, [])
  wakeups.value = ok(wk, [])
  if (ev.status === 'fulfilled') {
    target.events = ev.value.events
    target.issue = ev.value.issue
    resolveEventNames(ev.value.events)
    refreshRelationsOf({ projectId: pid, id: iid })
  }
}

/** 时间线：指派事件记的是用户 id，按 id 换姓名；其它事件的 actor 是用户名 */
function resolveEventNames(events: IssueEvent[]) {
  const ids: string[] = []
  const usernames: string[] = []
  for (const e of events) {
    if (e.actor) usernames.push(e.actor)
    if (e.kind !== 'assigned') continue
    for (const v of [e.fromValue, e.toValue]) {
      if (v && /^\d+$/.test(v)) ids.push(v)
    }
  }
  return names.ensure(usernames, ids)
}

/** 时间线一句话（全中文）：操作人和被指派人都显示姓名 */
function eventText(e: IssueEvent): string {
  const actorName = e.actor?.trim() ? names.nameOf(e.actor) : ''
  return issueEventText({ ...e, actor: actorName }, names.idNames())
}

async function loadParent(issue: TeamIssue) {
  parentInfo.value = null
  if (!issue.parentId) return
  const wanted = String(issue.id)
  const inList = issues.value.find(i => String(i.id) === String(issue.parentId) && i.projectId === issue.projectId)
  if (inList) {
    parentInfo.value = { id: inList.id, identifier: inList.identifier, title: inList.title }
    return
  }
  try {
    const d = await issueApi.detail(issue.projectId, issue.parentId)
    if (detail.value && String(detail.value.issue.id) === wanted) {
      parentInfo.value = { id: d.issue.id, identifier: d.issue.identifier, title: d.issue.title }
    }
  } catch { /* 父任务看不到就不显示 */ }
}

function openParent() {
  if (!parentInfo.value || !detail.value) return
  openDetail({ id: parentInfo.value.id, projectId: detail.value.issue.projectId })
}

/** 点评论里的 #12：列表里有就直接打开，没有按序号找一次 */
async function openByIdentifier(identifier: number) {
  if (!detail.value) return
  const pid = detail.value.issue.projectId
  const hit = issues.value.find(i => i.projectId === pid && Number(i.identifier) === identifier)
  if (hit) {
    openDetail(hit)
    return
  }
  try {
    const rows = await issueApi.search(pid, `#${identifier}`, { limit: 1 })
    if (rows[0]) openDetail(rows[0])
  } catch { /* 找不到就不跳 */ }
}

async function handleAssign(raw: string | string[] | null) {
  if (!detail.value) return
  const value = Array.isArray(raw) ? raw[0] ?? null : raw
  const pid = detail.value.issue.projectId
  const iid = Number(detail.value.issue.id)
  const before = detail.value.issue.assigneeId != null ? String(detail.value.issue.assigneeId) : null
  if (value === before) return
  try {
    const updated = await issueApi.assign(pid, iid, value ? Number(value) : null)
    assigneeDraft.value = updated.assigneeId != null ? String(updated.assigneeId) : null
    let text = '已取消指派'
    if (updated.assigneeName) {
      await names.ensure([updated.assigneeName])
      text = `已指派给 ${names.nameOf(updated.assigneeName)}，对方会收到通知`
    }
    ElMessage.success(text)
    await openDetail(detail.value.issue)
    await loadIssues()
  } catch (err: unknown) {
    notifyApiError(err, '指派失败')
    assigneeDraft.value = before
  }
}

/** 认领：没人负责的 Issue，项目成员把自己设为负责人（已被别人认领时后端返回 409） */
async function claim(issue: { id: number | string; projectId: string }) {
  try {
    await issueApi.claim(issue.projectId, issue.id)
    ElMessage.success('已认领，这条 Issue 现在由你负责')
    if (detail.value && String(detail.value.issue.id) === String(issue.id)) await openDetail(detail.value.issue)
    await loadIssues()
  } catch (err: unknown) {
    notifyApiError(err, '认领失败')
    // 多半是刚被别人认走了：刷新一下让人看到最新的负责人
    if (detail.value && String(detail.value.issue.id) === String(issue.id)) await openDetail(detail.value.issue)
  }
}

async function handleClaim() {
  if (!detail.value || claiming.value) return
  claiming.value = true
  try {
    await claim(detail.value.issue)
  } finally {
    claiming.value = false
  }
}

async function quickClaim(row: TeamIssue) {
  if (claimingId.value) return
  claimingId.value = String(row.id)
  try {
    await claim(row)
  } finally {
    claimingId.value = null
  }
}

async function handleSaveLabels(ids: number[]) {
  if (!detail.value) return
  savingLabels.value = true
  try {
    const updated = await issueApi.setLabels(detail.value.issue.projectId, detail.value.issue.id, ids)
    if (detail.value) detail.value.issue = { ...detail.value.issue, labels: updated.labels ?? [] }
    ElMessage.success('标签已更新')
    await loadIssues()
  } catch (err: unknown) {
    notifyApiError(err, '标签更新失败')
    labelDraft.value = detailLabels.value.filter(l => (detail.value?.issue.labels ?? []).includes(l.name)).map(l => Number(l.id))
  } finally {
    savingLabels.value = false
  }
}

async function handleAddComment() {
  if (!detail.value || !newCommentBody.value.trim()) {
    ElMessage.warning('请输入评论内容')
    return
  }
  addingComment.value = true
  try {
    const posted = await issueApi.addComment(
      detail.value.issue.projectId, detail.value.issue.id, newCommentBody.value.trim())
    newCommentBody.value = ''
    // 评论里 @ 了智能体却没有会唤醒它的规则：后端在返回的评论上带 wakeupHint（最终轮 #8）——
    // 明说这次不会触发任务，并给出「现在就交给智能体 / 添加唤醒规则」两个出口，而不是让人以为已经在跑了
    wakeupNotice.value = posted?.wakeupHint ?? null
    ElMessage.success(wakeupNotice.value ? '评论已发表（这次没有触发智能体任务，见下方提示）' : '评论已发表')
    // 评论列表和时间线立刻刷新
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    notifyApiError(err, '评论失败')
  } finally {
    addingComment.value = false
  }
}

/** 评论 @ 了智能体却没有唤醒规则时的提示（见 handleAddComment） */
const wakeupNotice = ref<IssueComment['wakeupHint']>(null)
/** 让任务区展开「交给智能体」并预选这个智能体；nonce 变一次触发一次 */
const dispatchRequest = ref<{ agentId: string; nonce: number } | null>(null)

function dispatchFromNotice() {
  if (!wakeupNotice.value) return
  dispatchRequest.value = { agentId: String(wakeupNotice.value.agentId), nonce: Date.now() }
  wakeupNotice.value = null
}

/** 顺着提示去加一条「评论时唤醒」的规则：预选被 @ 的那个智能体，滚到加规则的表单 */
async function addWakeupFromNotice() {
  if (!wakeupNotice.value) return
  newWakeup.kind = 'comment'
  newWakeup.agentId = String(wakeupNotice.value.agentId)
  if (!agents.value.length) agents.value = await agentApi.list().catch(() => [])
  wakeupNotice.value = null
  await nextTick()
  document.querySelector('.wakeup-form')?.scrollIntoView({ behavior: 'smooth', block: 'center' })
}

async function handleDeleteComment(comment: IssueComment) {
  if (!detail.value) return
  try {
    await issueApi.deleteComment(detail.value.issue.projectId, detail.value.issue.id, comment.id)
    ElMessage.success('评论已删除')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    notifyApiError(err, '删除失败')
  }
}

function pickFile() {
  fileInput.value?.click()
}

async function handleFileChosen(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || !detail.value) return
  uploading.value = true
  try {
    await issueApi.uploadAttachment(detail.value.issue.projectId, detail.value.issue.id, file)
    ElMessage.success('附件已上传')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    notifyApiError(err, '上传失败')
  } finally {
    uploading.value = false
  }
}

function attachmentDownloadUrl(attachment: IssueAttachment) {
  if (!detail.value) return '#'
  return issueApi.attachmentDownloadUrl(detail.value.issue.projectId, detail.value.issue.id, attachment.id)
}

async function handleDeleteAttachment(attachment: IssueAttachment) {
  if (!detail.value) return
  try {
    await issueApi.deleteAttachment(detail.value.issue.projectId, detail.value.issue.id, attachment.id)
    ElMessage.success('附件已删除')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    notifyApiError(err, '删除失败')
  }
}

function formatSize(size: number | string) {
  const bytes = Number(size)
  if (!bytes) return '0 B'
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  return (bytes / 1024 / 1024).toFixed(1) + ' MB'
}

async function handleAddSubtask() {
  if (!detail.value || !newSubtaskTitle.value.trim()) {
    ElMessage.warning('请输入子任务标题')
    return
  }
  addingSubtask.value = true
  try {
    await issueApi.create(detail.value.issue.projectId, {
      title: newSubtaskTitle.value.trim(),
      parentId: detail.value.issue.id,
    })
    newSubtaskTitle.value = ''
    ElMessage.success('子任务已创建')
    await reloadChildrenAndRelations()
    await loadIssues()
  } catch (err: unknown) {
    notifyApiError(err, '创建失败')
  } finally {
    addingSubtask.value = false
  }
}

async function handleAddRelation() {
  if (!detail.value || !newRelationToId.value) {
    ElMessage.warning('请先选择目标 issue')
    return
  }
  addingRelation.value = true
  try {
    await issueApi.addRelation(detail.value.issue.projectId, detail.value.issue.id,
      newRelationToId.value, newRelationKind.value)
    newRelationToId.value = null
    ElMessage.success('依赖已添加')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    notifyApiError(err, '添加失败')
  } finally {
    addingRelation.value = false
  }
}

async function handleRemoveRelation(relation: IssueRelation) {
  if (!detail.value) return
  try {
    await issueApi.removeRelation(detail.value.issue.projectId, detail.value.issue.id, relation.id)
    ElMessage.success('依赖已移除')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    notifyApiError(err, '移除失败')
  }
}

/** 点依赖关系里的目标：列表里有就直接打开，没有就用关系里带的标题信息 */
function openRelationTarget(r: IssueRelation) {
  if (!detail.value) return
  const target = issues.value.find(i => String(i.id) === String(r.toId))
  openDetail(target ?? { id: r.toId, projectId: detail.value.issue.projectId })
}

function relationLabel(kind: string) {
  return { blocked_by: '阻塞于', duplicates: '重复', related: '相关' }[kind] ?? kind
}

function relationTagType(kind: string): 'danger' | 'warning' | 'info' {
  const map: Record<string, 'danger' | 'warning' | 'info'> = {
    blocked_by: 'danger', duplicates: 'warning', related: 'info'
  }
  return map[kind] ?? 'info'
}

/** 流转状态：被未完成的 Issue 阻塞着、又要往前走时先确认（P30） */
async function handleStatus(value: string) {
  if (!detail.value) return
  const blockers = openBlockers(relations.value)
  if (needsBlockConfirm(value) && blockers.length) {
    const copy = blockConfirmCopy(value, blockers)
    try {
      await ElMessageBox.confirm(copy.body, copy.title, {
        type: 'warning', confirmButtonText: '仍要流转', cancelButtonText: '再想想', customStyle: { whiteSpace: 'pre-line' },
      })
    } catch {
      statusDraft.value = detail.value.issue.status
      return
    }
  }
  try {
    await issueApi.changeStatus(detail.value.issue.projectId, Number(detail.value.issue.id), value, detail.value.issue.revision)
    ElMessage.success('状态已更新')
    await openDetail(detail.value.issue)
    await loadIssues()
  } catch (err: unknown) {
    statusDraft.value = detail.value.issue.status
    notifyApiError(err, '状态更新失败')
  }
}

async function handlePriority(value: string) {
  if (!detail.value) return
  try {
    await issueApi.setPriority(detail.value.issue.projectId, Number(detail.value.issue.id), value)
    await openDetail(detail.value.issue)
    await loadIssues()
  } catch (err: unknown) {
    notifyApiError(err, '优先级更新失败')
  }
}

async function handleSaveDesc() {
  if (!detail.value) return
  try {
    await issueApi.update(detail.value.issue.projectId, Number(detail.value.issue.id), {
      description: descDraft.value,
      revision: detail.value.issue.revision,
    })
    ElMessage.success('已保存')
    await openDetail(detail.value.issue)
  } catch (err: unknown) {
    notifyApiError(err, '保存失败')
  }
}

const fileInput = ref<HTMLInputElement | null>(null)
const uploading = ref(false)

const columnsVisible = ref(false)
const columnDefs = ref<ColumnDef[]>([])
const newColumn = reactive({ name: '', type: 'text', options: '' })

/** 「a, b」→ JSON 数组字符串（下拉列的 options 后端存 JSON） */
function optionsToJson(raw: string) {
  const items = raw.split(/[,，]/).map(s => s.trim()).filter(Boolean)
  return items.length ? JSON.stringify(items) : undefined
}

async function openColumns() {
  columnsVisible.value = true
  try {
    columnDefs.value = await issueApi.columns(projectId.value)
  } catch {
    ElMessage.error('加载列定义失败')
  }
}

async function handleCreateColumn() {
  if (!newColumn.name.trim()) {
    ElMessage.warning('请输入列名')
    return
  }
  try {
    await issueApi.createColumn(projectId.value, {
      name: newColumn.name.trim(),
      type: newColumn.type,
      options: newColumn.type === 'select' ? optionsToJson(newColumn.options) : undefined,
    })
    newColumn.name = ''
    newColumn.options = ''
    columnDefs.value = await issueApi.columns(projectId.value)
  } catch (err: unknown) {
    notifyApiError(err, '添加失败')
  }
}

async function handleDeleteColumn(row: ColumnDef) {
  try {
    await issueApi.deleteColumn(projectId.value, row.id)
    columnDefs.value = await issueApi.columns(projectId.value)
  } catch (err: unknown) {
    notifyApiError(err, '删除失败')
  }
}

function formatTime(ts: number | string) {
  if (!ts) return '-'
  const n = Number(ts)
  if (!Number.isFinite(n)) return '-'
  return new Date(n < 1e12 ? n * 1000 : n).toLocaleString()
}

// ── 唤醒规则（M2.5，issue 详情内维护）──
interface WakeupRow {
  id: string; kind: string; condition: string; instruction: string | null
  agentId: string | null; active: boolean; lastFiredAt: string | null
}
const WAKEUP_KINDS = wakeupKinds
const wakeups = ref<WakeupRow[]>([])
const agents = ref<AgentItem[]>([])
const addingWakeup = ref(false)
const newWakeup = reactive({
  kind: 'comment', agentId: '' as string,
  at: '' as string, intervalSeconds: 86400,
  refIssueId: null as string | null, refStatus: 'done',
  instruction: '',
})

const wakeupReady = computed(() => {
  // 智能体必选：触发时才知道交给谁执行（2026-12-16 角色复测：留空=默认没有后端解析，只会生成死任务）
  if (!newWakeup.agentId) return false
  if (newWakeup.kind === 'time_once') return !!newWakeup.at
  if (newWakeup.kind === 'other_issue_status') return !!newWakeup.refIssueId
  return true
})

/** 把表单拼成后端的 condition JSON（各类型必填项不同，缺失的由 wakeupReady 拦住） */
function buildCondition(): string {
  switch (newWakeup.kind) {
    case 'time_once':
      return JSON.stringify({ at: Number(newWakeup.at) })
    case 'time_periodic':
      return JSON.stringify({ intervalSeconds: newWakeup.intervalSeconds })
    case 'field_change':
      return JSON.stringify({ value: newWakeup.refStatus })
    case 'other_issue_status':
      return JSON.stringify({ issueId: Number(newWakeup.refIssueId), status: newWakeup.refStatus })
    default:
      return '{}'
  }
}

function humanSeconds(sec: number) {
  const hit = INTERVALS.find(o => o.value === sec)
  if (hit) return hit.label
  return sec >= 86400 ? `每 ${Math.round(sec / 86400)} 天` : sec >= 3600 ? `每 ${Math.round(sec / 3600)} 小时` : `每 ${Math.round(sec / 60)} 分钟`
}

function wakeupConditionText(w: WakeupRow): string {
  try {
    const c = JSON.parse(w.condition || '{}') as Record<string, unknown>
    if (w.kind === 'time_once' && c.at) return `触发于 ${formatTime(c.at as string)}`
    if (w.kind === 'time_periodic' && c.intervalSeconds) return humanSeconds(Number(c.intervalSeconds))
    if (w.kind === 'field_change' && c.value) return `状态变为「${statusLabel(String(c.value))}」`
    if (w.kind === 'other_issue_status') {
      // 显示项目内序号 + 标题（用户看得懂的），不是数据库 id
      const ref = issues.value.find(i => String(i.id) === String(c.issueId))
      const target = ref ? `#${ref.identifier} ${ref.title}` : `issue #${c.issueId ?? '?'}`
      return `${target} 变为「${statusLabel(String(c.status ?? ''))}」`
    }
    if (w.kind === 'comment' && c.username) return `仅 ${names.nameOf(String(c.username))} 的评论`
    // 没有更细的条件（如「有人评论时」不限定谁）：类别 tag 已经写了，这里别再重复一遍（2026-12-16 复测：同文显示两遍）
    return ''
  } catch {
    return w.condition
  }
}

async function handleAddWakeup() {
  if (!detail.value) return
  addingWakeup.value = true
  try {
    await teamOpsApi.createWakeup(detail.value.issue.projectId, detail.value.issue.id, {
      kind: newWakeup.kind, condition: buildCondition(),
      instruction: newWakeup.instruction.trim() || undefined,
      agentId: newWakeup.agentId || undefined,
    })
    newWakeup.instruction = ''
    newWakeup.at = ''
    await reloadChildrenAndRelations()
    ElMessage.success('唤醒规则已添加')
  } catch (err: unknown) {
    notifyApiError(err, '添加失败')
  } finally {
    addingWakeup.value = false
  }
}

async function handleDeleteWakeup(w: WakeupRow) {
  if (!detail.value) return
  try {
    await teamOpsApi.deleteWakeup(detail.value.issue.projectId, detail.value.issue.id, w.id)
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    notifyApiError(err, '删除失败')
  }
}

// ── 唤醒规则编辑（P2：之前只能删了重建）──
const wakeupEditVisible = ref(false)
const wakeupEditSaving = ref(false)
const editingWakeupId = ref<string | null>(null)
const wakeupEdit = reactive({ kind: 'comment', agentId: '', at: '', intervalSeconds: 3600, refIssueId: null as string | null, refStatus: '', instruction: '' })

function openEditWakeup(w: WakeupRow) {
  editingWakeupId.value = String(w.id)
  wakeupEdit.kind = w.kind
  wakeupEdit.agentId = w.agentId ? String(w.agentId) : ''
  wakeupEdit.instruction = w.instruction || ''
  wakeupEdit.at = ''
  wakeupEdit.refIssueId = null
  wakeupEdit.refStatus = ''
  try {
    const c = JSON.parse(w.condition || '{}')
    if (w.kind === 'time_once' && c.at) wakeupEdit.at = String(c.at)
    if (w.kind === 'time_periodic' && c.intervalSeconds) wakeupEdit.intervalSeconds = Number(c.intervalSeconds)
    if (w.kind === 'field_change' && c.value) wakeupEdit.refStatus = String(c.value)
    if (w.kind === 'other_issue_status') { wakeupEdit.refIssueId = String(c.issueId ?? ''); wakeupEdit.refStatus = String(c.status ?? '') }
  } catch { /* 条件解析不了就只改能改的字段 */ }
  wakeupEditVisible.value = true
}

function buildEditCondition(): string {
  switch (wakeupEdit.kind) {
    case 'time_once': return JSON.stringify({ at: Number(wakeupEdit.at) || 0 })
    case 'time_periodic': return JSON.stringify({ intervalSeconds: Number(wakeupEdit.intervalSeconds) || 3600 })
    case 'field_change': return JSON.stringify({ value: wakeupEdit.refStatus })
    case 'other_issue_status': return JSON.stringify({ issueId: wakeupEdit.refIssueId, status: wakeupEdit.refStatus })
    default: return '{}'
  }
}

async function handleSaveWakeup() {
  if (!detail.value || !editingWakeupId.value) return
  wakeupEditSaving.value = true
  try {
    await teamOpsApi.updateWakeup(detail.value.issue.projectId, detail.value.issue.id, editingWakeupId.value, {
      kind: wakeupEdit.kind, condition: buildEditCondition(),
      instruction: wakeupEdit.instruction.trim() || undefined,
      agentId: wakeupEdit.agentId || undefined,
    })
    wakeupEditVisible.value = false
    await reloadChildrenAndRelations()
    ElMessage.success('唤醒规则已更新')
  } catch (err: unknown) {
    notifyApiError(err, '保存失败')
  } finally {
    wakeupEditSaving.value = false
  }
}

// ── 初始化 ──
onMounted(async () => {
  await teamStore.load()
  // 深链：?project= 指定团队项目（书签 / 外部链接；看板「去派发」等站内跳转已改走共享的当前项目，不带参数）
  const q = route.query
  if (typeof q.project === 'string' && teamStore.projects.some(p => p.id === q.project)) {
    teamStore.setCurrent(q.project)
  }
  Object.assign(filters, filtersFromQuery(q))
  scope.value = q.scope === 'all' ? 'all' : 'project'
  await loadJoinedProjects()
  if (scope.value === 'all') {
    await Promise.all(joinedProjects.value.map(p => labelsOf(p.id)))
    if (!joinedProjects.value.length) scope.value = 'project'
  }
  await loadIssues()
  await loadLabelsAndViews()
  // 项目清单就绪后再接住首页带来的「打开某条 issue」请求
  onFront()
})
</script>

<style scoped>
.loading-block {
  height: 160px;
}

.mb {
  margin-bottom: 12px;
}

.link {
  margin-left: 8px;
}

.scope-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

/* 快速筛选 */
.quick-tabs {
  display: flex;
  gap: 4px;
  margin-bottom: 10px;
  border-bottom: 1px solid var(--color-border);
}

.quick-tab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px 8px;
  border: 0;
  border-bottom: 2px solid transparent;
  margin-bottom: -1px;
  background: transparent;
  font: inherit;
  font-size: var(--fs-14);
  color: var(--color-text-secondary);
  cursor: pointer;
  transition: color var(--dur), border-color var(--dur);
}

.quick-tab:hover {
  color: var(--color-text-primary);
}

.quick-tab.on {
  color: var(--color-accent-hover);
  border-bottom-color: var(--color-accent);
  font-weight: 600;
}

.qt-n {
  min-width: 20px;
  padding: 0 6px;
  border-radius: 9px;
  background: var(--color-surface-2);
  font-size: var(--fs-12);
  line-height: 18px;
  text-align: center;
  color: var(--color-text-muted);
}

.quick-tab.on .qt-n {
  background: var(--color-accent-light);
  color: var(--color-accent-hover);
}

.sub-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 6px;
}

.inline-add {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin-top: 8px;
}

.inline-add > .el-input,
.inline-add > .el-select,
.inline-add > .user-picker,
.inline-add > .issue-picker,
.inline-add > .mention-box {
  flex: 1;
  min-width: 0;
}

.inline-add > .el-button {
  flex: none;
}

/* 详情：状态/优先级并排 */
.field-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0 16px;
}

.assign-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 4px 6px;
  margin: -4px -6px;
  border-radius: var(--radius-sm);
  transition: background-color 0.3s;
}

.assign-row.pulse {
  background: var(--color-accent-light);
}

.section-hint {
  margin: -8px 0 10px;
  font-size: var(--fs-12);
  line-height: 1.6;
  color: var(--color-text-muted);
}

.warn-hint {
  margin: 0 0 8px;
  color: var(--color-warn);
}

.wakeup-cond {
  font-size: var(--fs-14);
}

.ellipsis {
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wakeup-form {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 10px;
  padding: 12px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
}

/* P8：唤醒规则编辑对话框里的说明行 */
.wakeup-edit-hint {
  margin: 0;
  font-size: 12px;
  color: var(--color-text-secondary);
}

.wakeup-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.assignee {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  vertical-align: middle;
}

.comment-row {
  margin-bottom: 10px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}

.comment-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 4px;
}

.comment-body {
  white-space: pre-wrap;
  word-break: break-word;
}

.ref-link {
  vertical-align: baseline;
  font-weight: 600;
}

.comment-add {
  align-items: flex-end;
}

.comment-add-label {
  width: 100%;
  margin: 0 0 4px;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

/* P0-4 唤醒智能体提示行：chip 与说明并排 */
.wake-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}

.wake-row .muted {
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

/* 操作被禁用时给的一句原因 */
.perm-note {
  margin: 4px 0 0;
  font-size: var(--fs-12);
  line-height: 1.6;
  color: var(--color-text-muted);
}

.parent-line {
  margin: 0 0 8px;
  font-size: var(--fs-14);
}

.tags-line {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
  min-height: 24px;
}

/* 评审条（最终轮 #10）：停在「评审中」时放在抽屉最上面 */
.review-box {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 8px 10px;
  margin-bottom: 12px;
  border: 1px solid var(--el-color-success-light-5);
  border-radius: var(--radius-sm);
  background: var(--el-color-success-light-9);
  font-size: var(--fs-13);
}

.wakeup-notice-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 6px;
}

.label-dot {
  display: inline-block;
  width: 10px;
  height: 10px;
  margin-right: 6px;
  border-radius: 50%;
  vertical-align: middle;
}

/* 列表 / 看板上的关系小字 */
.rel-line {
  margin-top: 2px;
  font-size: var(--fs-12);
  line-height: 1.5;
  color: var(--color-text-muted);
}

.rel-line.blocked {
  color: var(--color-danger);
}

.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.filter-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 16px;
}

.spring {
  flex: 1;
}

.board {
  display: flex;
  gap: 12px;
  overflow-x: auto;
  padding-bottom: 8px;
}

.board-col {
  flex: 1;
  min-width: 220px;
  background: var(--el-fill-color-lighter, #f5f7fa);
  border-radius: 6px;
  padding: 8px;
}

.board-col-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-weight: 600;
  margin-bottom: 8px;
}

.board-card {
  background: #fff;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  padding: 8px;
  margin-bottom: 8px;
  cursor: pointer;
}

.board-empty {
  padding: 10px 4px;
  text-align: center;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.board-card-title {
  font-size: 13px;
  margin-bottom: 6px;
}

.board-card-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.picker-empty {
  margin: 0;
  padding: 12px;
  text-align: center;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

@media (max-width: 720px) {
  .field-grid {
    grid-template-columns: 1fr;
  }
}
</style>
