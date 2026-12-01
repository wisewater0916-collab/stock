<script setup lang="ts">
// 6자리 OTP 입력. 숫자만 받고, 6자리가 되면 submit을 알린다.
const model = defineModel<string>({ required: true })
const emit = defineEmits<{ submit: [] }>()
defineProps<{ disabled?: boolean; autofocus?: boolean }>()

function onInput(e: Event) {
  const v = (e.target as HTMLInputElement).value.replace(/\D/g, '').slice(0, 6)
  model.value = v
  ;(e.target as HTMLInputElement).value = v
}
</script>

<template>
  <input
    class="code"
    inputmode="numeric"
    autocomplete="one-time-code"
    maxlength="6"
    placeholder="000000"
    :value="model"
    :disabled="disabled"
    :autofocus="autofocus"
    @input="onInput"
    @keydown.enter="model.length === 6 && emit('submit')"
  />
</template>
