<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import type { Credit } from '@/shared/media/domain'
import Artwork from './Artwork.vue'
import ShelfNavigation from './ShelfNavigation.vue'

const props=defineProps<{
  credits:Credit[]
  source:string
  overflow?:{prev:boolean;next:boolean}
  isFeatured:(person:Credit)=>boolean
}>()
const emit=defineEmits<{select:[person:Credit];measure:[rail:HTMLElement]}>()
const {t}=useI18n()
const cast=computed(()=>props.credits.map(person=>({
  person,name:person.name,detail:person.director?t('director'):person.role,folder:false,key:'person:'+person.id,
  feature:{cover:!!person.id && !!person.tag,backdrop:false,tags:[person.id && person.tag || '',''] as [string,string],overview:'',genres:[],rating:null,minutes:null}
})))
</script>

<template>
  <section class="shelf cast">
    <h2>{{t('castAndCrew')}}</h2>
    <div class="row rail" data-rail="cast" @scroll.passive="emit('measure',$event.currentTarget as HTMLElement)">
      <component :is="actor.person.id?'button':'div'" v-for="actor in cast" :key="actor.key+actor.name+actor.person.director" class="credit"
        :data-testid="actor.person.id && !actor.person.director?'actor-films':undefined" :aria-pressed="actor.person.id?isFeatured(actor.person):undefined"
        :data-tip="actor.person.id?t('personFilms',{name:actor.name}):undefined" @click="emit('select',actor.person)">
        <span class="portrait" aria-hidden="true">
          <Artwork v-if="actor.feature.cover" :id="source" :item="actor"/>
          <template v-else>{{actor.name.slice(0,1)}}</template>
        </span>
        <span class="cut">{{actor.name}}</span><small v-if="actor.detail" class="cut">{{actor.detail}}</small>
      </component>
    </div>
    <ShelfNavigation :overflow="overflow"/>
  </section>
</template>
