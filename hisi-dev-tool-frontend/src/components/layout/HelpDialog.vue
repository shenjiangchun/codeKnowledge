<template>
  <el-dialog
    :model-value="modelValue"
    title="帮助"
    width="min(560px, 100vw - 32px)"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <div class="help-body">
      <section>
        <h4>团队项目 vs 分析项目</h4>
        <p>团队项目管人、Issue 和协作（成员、小队、文档都挂在它下面）；分析项目是代码仓库，管代码图谱、架构诊断的数据范围。两个是两回事。</p>
      </section>
      <section>
        <h4>怎么让智能体开工</h4>
        <p>在 Issue 里建一条唤醒规则（触发条件 + 交给哪个智能体），满足条件时智能体会自动接手；也可以在评论里 <b>@智能体名</b> 直接唤醒（只有 @到智能体的评论才会唤醒，普通讨论不会触发）。人工门回复「确认 A / 驳回 / 追问」不会被当成新任务。</p>
      </section>
      <section>
        <h4>智能体在哪写代码</h4>
        <p>团队项目的「项目设置」里登记代码目录（本机 git 仓库路径）与基线分支。智能体在隔离的开发目录里读代码、写修复分支，交付后分支引回仓库，你的工作区不会被碰。</p>
      </section>
      <section>
        <h4>待确认中心与收件箱</h4>
        <p>顶栏「待确认」只统计与你和你所在项目有关、需要你处理的事项；「运行中」是进行中/排队中的任务托盘；收件箱是通知（@ 提及、申请、审批结果等）。</p>
      </section>
      <section>
        <h4>快捷键与入口</h4>
        <p>Ctrl + K 打开搜索面板，可跳任意页面；Issues 在「协作 → Issues」；技术债在「协作 → 技术债看板」。</p>
      </section>
    </div>
    <template #footer>
      <el-button type="primary" @click="emit('update:modelValue', false)">知道了</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>()
</script>

<style scoped>
.help-body section {
  margin-bottom: 14px;
}
.help-body h4 {
  margin: 0 0 4px;
  font-size: 14px;
}
.help-body p {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--el-text-color-regular);
}
</style>
