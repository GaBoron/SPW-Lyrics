<script setup lang="ts">
import { ref } from 'vue'

const delay = ref(500)
</script>

<template>
  <section class="demo" aria-label="歌词延迟练习">
    <p>歌词延迟示例</p>
    <div class="track">
      <span>歌声</span><b>一</b><b>二</b><b>三</b>
    </div>
    <div class="track words" :style="{ '--shift': delay / 50 + '%' }">
      <span>歌词</span><b>一</b><b>二</b><b>三</b>
    </div>
    <div class="choices">
      <button v-for="(label, i) in ['歌词提前', '同步', '歌词滞后']" :key="label"
        :aria-pressed="delay === (1 - i) * 500" @click="delay = (1 - i) * 500">
        {{ label }}
      </button>
    </div>
    <p aria-live="polite">{{ delay === 0 ? '已同步，延迟保持 0 毫秒。' :
      delay > 0 ? '提前半秒，在「时间调整」填 500。' : '滞后半秒，在「时间调整」填 -500。' }}</p>
  </section>
</template>

<style scoped>
.demo {
  width: min(100%, 420px);
  margin: auto;
  padding: clamp(18px, 4vw, 32px);
  background: #254887;
  color: white;
  border-radius: 24px;
  font-size: 15px;
  line-height: 1.7;
}
.track {
  display: grid;
  grid-template-columns: 19% repeat(3, 23%);
  text-align: center;
  align-items: center;
  margin: 22px 0;
}
.track span { text-align: left; }
.track b { font-size: 25px; line-height: 1.3; }
.words b { color: #a9fae9; transform: translateX(calc(var(--shift) * -4)); }
.choices { display: flex; gap: 6px; margin: 24px 0 14px; }
button { flex: 1; padding: 8px 0; border: 1px solid #92b6ee; border-radius: 10px; }
button[aria-pressed=true] { background: #a9fae9; color: #173366; }
button:focus-visible { outline: 3px solid white; outline-offset: 2px; }
@media (prefers-reduced-motion: no-preference) {
  .words b { transition: transform .22s ease; }
}
</style>
