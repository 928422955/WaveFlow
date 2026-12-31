<script setup lang="ts">
import { RouterView } from 'vue-router'
import AppTooltip from './components/AppTooltip.vue'
import { provideDesktop } from './desktop/context'
import LibraryDialogs from './features/library/components/LibraryDialogs.vue'
import SourceEditor from './features/sources/components/SourceEditor.vue'

const shell=provideDesktop()
</script>

<template>
  <AppTooltip/>
  <RouterView v-slot="{Component}">
    <KeepAlive :include="shell.playing.value?['LibraryPage','PlayerPage']:['LibraryPage']">
      <component :is="Component"/>
    </KeepAlive>
  </RouterView>
  <RouterView v-slot="{Component}" name="settings">
    <Transition name="prefs">
      <component :is="Component" v-if="Component"/>
    </Transition>
  </RouterView>
  <SourceEditor :ref="shell.editor"/>
  <LibraryDialogs/>
</template>
