import type { Card, SearchHit } from '@/shared/media/domain'
import type { MovieLookup } from '../composables/useMovieLibrary'
import type { useEpisodeUpdates } from '../composables/useEpisodeUpdates'
import { type HomeLayout } from './discovery'
import { type Item, type SavedTitle, type Source } from '@/shared/media/domain'

export interface Shelf {
  label:string
  entries:Card[]
  shape:string
}

export type CinemaProps={source:Source,sources:Source[],saved:SavedTitle[],items:Card[],trail:Item[],seasons:Item[],smart:boolean,search:string,playing:boolean,singleLibrary:boolean,expanded:string,posterSize:string,selection?:Card,detailLoading:boolean,
  filmCards:Card[],updates:ReturnType<typeof useEpisodeUpdates>,layout:HomeLayout,works:MovieLookup,progressMap:Map<string,SavedTitle>,unavailable:Set<string>}
export type CinemaEvents={choose:[item:Item],navigate:[path:Item[]],startSeries:[item:Item],openSaved:[title:SavedTitle],updateShelf:[title:SavedTitle,remove:boolean],correct:[item:Item],expand:[label:string],details:[item:Card],copy:[item:Card],show:[hit:SearchHit,season?:number,special?:Item],back:[],playDetail:[item:Card,mode?:'resume'|'restart'],version:[value:string]}
