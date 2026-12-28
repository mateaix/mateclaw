<template>
  <section class="graph-list" :class="{ compact }">
    <button class="choose" :title="tr('pick')" @click="chat.picker = true">
      <el-icon><Share /></el-icon><span v-if="!compact">{{ chat.current?.state.info?.name || tr('pick') }}</span>
      <el-icon v-if="!compact"><ArrowDown /></el-icon>
    </button>
    <div v-if="!compact" class="tools">
      <el-input v-model="chat.search" clearable size="small" :prefix-icon="Search" :placeholder="tr('search')" />
      <button :aria-pressed="chat.archived" :title="tr('archived')" @click="chat.archived = !chat.archived">
        <el-icon><FolderOpened /></el-icon>
      </button>
      <button :title="tr('refresh')" @click="chat.list()"><el-icon><Refresh /></el-icon></button>
    </div>
    <button v-if="chat.admin && !compact" class="review" @click="review = true; chat.reviews()">
      <el-icon><Checked /></el-icon>{{ tr('reviews') }}
    </button>
    <div class="scroll">
      <small v-if="!compact">{{ tr(chat.archived ? 'archived' : 'recent') }}</small>
      <div v-for="row in chat.filtered" :key="row.id" class="entry" :class="{ chosen:chat.selected === row.id }">
        <button :title="row.title + ' · v' + row.revision" class="select" @click="chat.show(row.id); emit('chosen')">
          <span class="symbol">{{ row.name.slice(0,1) }}<i v-if="chat.hasUnread(row.id)" /></span>
          <span v-if="!compact" class="title">{{ row.title }}
            <small>v{{ row.revision }} · {{ row.available ? (row.runId ? t('graphRun.status.' + row.status) : date(row.lastActiveAt)) : tr('unavailable') }}</small>
          </span>
        </button>
        <el-dropdown v-if="!compact" trigger="click" @command="(key:string) => action(row,key)">
          <button :title="t('common.more')" class="more"><el-icon><MoreFilled /></el-icon></button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="pin">{{ tr(row.pinned ? 'unpin' : 'pin') }}</el-dropdown-item>
              <el-dropdown-item command="rename">{{ tr('rename') }}</el-dropdown-item>
              <el-dropdown-item command="archive" :disabled="!!row.runId">{{ tr(row.archived ? 'unarchive' : 'archive') }}</el-dropdown-item>
              <el-dropdown-item command="delete" divided :disabled="!!row.runId">{{ tr('delete') }}</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
      <p v-if="!compact && chat.error" role="alert">{{ tr(chat.error) }}</p>
      <p v-else-if="!compact && chat.loading">{{ tr('loading') }}</p>
      <p v-else-if="!compact && !chat.filtered.length">{{ tr(chat.search ? 'noMatches' : 'empty') }}</p>
      <button v-if="chat.more && !chat.loading" class="review" @click="chat.list(true)">{{ compact ? '…' : tr('more') }}</button>
    </div>
    <GraphPickerDialog v-if="chat.picker" :chat="chat" @chosen="emit('chosen')" />
    <el-dialog v-if="chat.active && chat.admin" v-model="review" :title="tr('reviews')" width="min(460px,92vw)" append-to-body>
      <p v-if="chat.error" role="alert">{{ tr(chat.error) }}</p>
      <p v-else-if="!chat.approvals.length">{{ tr('none') }}</p>
      <div class="approval" v-for="item in chat.approvals" :key="item.waitId">
        <small>#{{ item.runId }} · {{ tr('turn') }} {{ item.turn }}</small>
        <p>{{ item.prompt }}</p>
        <GraphApprovalCard :disabled="chat.editing" @decide="decision => chat.approve(item, decision)" />
      </div>
    </el-dialog>
  </section>
</template>
<script setup lang="ts">
import { ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { Share, ArrowDown, Search, FolderOpened, MoreFilled, Refresh, Checked } from '@element-plus/icons-vue'
import { ElMessageBox } from 'element-plus/es/components/message-box/index'
import { mcConfirm } from '@/components/common/useConfirm'
import type { GraphConversation } from '@/api/agentGraphChat'
import type { GraphChat } from '@/composables/agent-graph/useGraphChat'
import GraphPickerDialog from './GraphPickerDialog.vue'
import GraphApprovalCard from './GraphApprovalCard.vue'

const props = defineProps<{chat:GraphChat; compact:boolean}>()
const emit = defineEmits<{chosen:[]}>()
const { t, locale } = useI18n()
const tr = (key:string) => t('graphChat.' + key)
const review = ref(false)
watch(() => props.chat.active, () => { review.value = false })
function date(value:string) {
  return new Date(value).toLocaleString(locale.value, { month:'numeric', day:'numeric', hour:'2-digit', minute:'2-digit' })
}
async function action(row:GraphConversation, key:string) {
  const chat = props.chat
  if (key === 'pin') return chat.edit(row, { pinned:!row.pinned })
  if (key === 'archive') return chat.edit(row, { archived:!row.archived })
  if (key === 'rename') {
    const result = await ElMessageBox.prompt(tr('rename'), { inputValue:row.title,
      inputValidator:value => !!value?.trim() && value.length <= 256 }).catch(() => null)
    if (result) await chat.edit(row, { title:result.value.trim() })
  }
  if (key === 'delete' && await mcConfirm({ message:tr('confirmDelete') })) await chat.edit(row)
}
</script>
<style scoped>
.graph-list { display:flex; flex:1; min-height:0; flex-direction:column; gap:10px; padding:10px 10px 0; font-size:13px; color:var(--mc-text-primary); }
button { display:flex; align-items:center; cursor:pointer; gap:7px; color:inherit; min-width:0; }
button:hover,button[aria-pressed=true],.chosen { color:var(--mc-accent); }
.choose,.symbol { background:var(--mc-panel-raised); border:1px solid var(--mc-border-light); border-radius:10px; }
.choose { padding:10px; width:100%; font-weight:600; }
.choose span,.title,.title small { overflow:hidden; white-space:nowrap; text-overflow:ellipsis; text-align:left; flex:1; }
.tools,.entry { display:flex; align-items:center; gap:4px; }
.tools button,.more { padding:6px; font-size:15px; border-radius:6px; }
.tools button[aria-pressed=true],.review:hover,.entry:hover { background:var(--mc-bg-muted); }
.review { color:var(--mc-text-secondary); padding:6px; border-radius:8px; }
.scroll { flex:1; overflow:auto; }
small,p { display:block; font-size:12px; color:var(--mc-text-secondary); }
.scroll>small { margin:6px 6px 10px; }
.entry { border-radius:11px; padding:3px; margin-bottom:4px; }
.chosen { background:color-mix(in srgb,var(--mc-accent) 10%,transparent); }
.select { flex:1; padding:6px 2px; font-weight:600; }
.symbol { width:32px; height:32px; flex:none; display:grid; place-items:center; position:relative; color:var(--mc-accent); }
.symbol i { position:absolute; top:-2px; right:-2px; height:7px; width:7px; background:var(--mc-accent); border-radius:50%; }
.title small { margin-top:3px; font-weight:400; }
.compact { padding:8px 4px; }
.compact .choose,.compact .select { justify-content:center; }
.approval { padding:12px; border-bottom:1px solid var(--mc-border); overflow-wrap:anywhere; }
p { padding:14px 4px; }
</style>
