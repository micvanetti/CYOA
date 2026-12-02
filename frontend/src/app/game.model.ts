export interface Choice {
  description: string;
  consequenceText: string;
  healthChange: number;
  gotoId: number;
}

export interface Section {
  id: number;
  text: string;
  type: 'BEGIN' | 'NODE' | 'END';
  outcome: 'NONE' | 'VICTORY' | 'ENDING';
  options: Choice[];
}

export interface Adventure {
  title: string;
  genre: string;
  sections: Section[];
}

export interface BookSummary {
  id: string;
  title: string;
  author: string | null;
  description: string | null;
  genre: string | null;
  sections: number;
  /** true while the local model is still writing the description and genre */
  pending: boolean;
}

export type Difficulty = 'Easy' | 'Medium' | 'Hard' | 'Very Hard';

export interface Decision {
  fromSectionId: number;
  choice: string;
  toSectionId: number;
  healthChange: number;
  consequenceText: string;
  healthAfter: number;
}

export interface GameState {
  gameId: string;
  adventure: Adventure;
  difficulty: Difficulty | null;
  currentSectionId: number;
  health: number;
  visitedSections: number[];
  decisions: Decision[];
  finished: boolean;
  victory: boolean;
  dead: boolean;
  lastConsequence: string | null;
  lastHealthChange: number | null;
  storyReady: boolean;
  storyGenerating: boolean;
  storyError: string | null;
  /** Increases on every change on the server; used to ignore out-of-order updates. */
  revision: number;
  /** A ready-made book: no difficulty choice, so no difficulty tag either. */
  library: boolean;
}

export interface GameSave {
  format: 'adventure-game-save';
  version: 1;
  gameId: string;
  adventure: Adventure;
  difficulty: Difficulty;
  currentSectionId: number;
  health: number;
  visitedSections: number[];
  decisions: Decision[];
  paused: boolean;
  finished: boolean;
  victory: boolean;
  dead: boolean;
  library?: boolean;
}