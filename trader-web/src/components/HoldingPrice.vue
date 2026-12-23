<script setup lang="ts">
import { num } from '../lib/format'
defineProps<{ price: number | null, label: string, hint: string }>()
</script>

<template>
  <el-popover v-if="hint" trigger="click" placement="bottom" :width="290">
    <template #reference>
      <button type="button" class="holding-price" :title="hint" @click.stop>
        {{ num(price) }}<span v-if="label" class="stamp" :class="{ conflict: label.includes('冲突'), previous: label.endsWith('价') }">{{ label }}</span>
      </button>
    </template>
    <div class="price-details">
      <div v-for="(line, index) in hint.split(' · ')" :key="index">{{ line }}</div>
    </div>
  </el-popover>
  <span v-else>{{ num(price) }}</span>
</template>

<style scoped>
.holding-price { font: inherit; color: inherit; background: transparent; border: 0; padding: 3px 0; cursor: pointer; }
.stamp { display: inline-block; margin-left: 3px; font-size: 10px; line-height: 14px; padding: 0 3px; border-radius: 3px;
  color: var(--el-color-warning); background: var(--el-color-warning-light-9); }
.stamp.previous { color: var(--el-color-info); background: var(--el-color-info-light-9); }
.stamp.conflict { color: var(--el-color-danger); background: var(--el-color-danger-light-9); }
.price-details { font-variant-numeric: tabular-nums; line-height: 1.65; }
</style>
