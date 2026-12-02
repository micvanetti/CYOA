import { NgTemplateOutlet } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import { Component, HostListener, OnDestroy, OnInit, computed, inject, signal } from '@angular/core';
import { Subscription, catchError, switchMap, takeWhile, timer } from 'rxjs';
import { GameApi } from './game-api';
import { BookSummary, Choice, Difficulty, GameState } from './game.model';

interface GenreCard { name: string; label: string; description: string; }

@Component({
  selector: 'app-root',
  standalone: true,
  imports: [NgTemplateOutlet],
  templateUrl: './app.html',
  styleUrl: './app.css'
})
export class App implements OnInit, OnDestroy {
  private readonly api = inject(GameApi);
  protected readonly genres: GenreCard[] = [
    // name is what the backend receives; label and description are what the card shows.
    { name: 'Fantasy Quest', label: 'Fantasy Quest', description: 'Magic, monsters, and treasure hunts where you guide a hero along branching paths.' },
    { name: 'Science Fiction', label: 'Science Fiction', description: 'Space exploration, time travel, and alien worlds where your choices chart the route.' },
    { name: 'Mystery & Detective', label: 'Mystery', description: 'Clues, logic puzzles, and whodunits where decisions lead to suspects and solutions.' },
    { name: 'Horror', label: 'Horror', description: 'Haunted places and dangerous creatures, from spooky-silly to dark and tense.' },
    { name: 'Historical Fiction', label: 'Historical Fiction', description: 'Adventures in past eras and real events where your decisions shape what follows.' },
    { name: 'Espionage & Spy', label: 'Espionage', description: 'Undercover missions and secret identities where one wrong move can blow your cover.' },
    { name: 'Steampunk & Alternate Reality', label: 'Alternate Reality', description: 'Retro-tech, zeppelins, and strange alternate worlds with branching stories.' },
    { name: 'Prison Break', label: 'Prison Break', description: 'Plan an escape from a castle, prison, or another heavily guarded place.' }
  ];
  protected readonly difficulties: Difficulty[] = ['Easy', 'Medium', 'Hard', 'Very Hard'];

  protected readonly game = signal<GameState | null>(null);
  protected readonly loading = signal(false);
  protected readonly resumeCode = signal<string | null>(null);
  protected readonly resumeOpen = signal(false);
  protected readonly saving = signal(false);
  protected readonly error = signal('');
  protected readonly selectedGenre = signal('');
  /** Set from the moment a genre is clicked until the player has chosen a difficulty (AI-written stories). */
  protected readonly setup = signal<{ genre: string } | null>(null);
  protected readonly chosenDifficulty = signal<Difficulty | null>(null);
  private startToken = 0;
  protected readonly books = signal<BookSummary[]>([]);
  protected readonly libraryLoaded = signal(false);
  protected readonly searchText = signal('');
  protected readonly genreFilter = signal('');
  protected readonly bookGenres = computed(() => [...new Set(
    this.books().map(book => book.genre).filter((genre): genre is string => !!genre))].sort());
  protected readonly visibleBooks = computed(() => {
    const words = this.searchText().toLowerCase().split(/\s+/).filter(Boolean);
    const genre = this.genreFilter();
    return this.books().filter(book => {
      if (genre && book.genre !== genre) return false;
      const haystack = `${book.title} ${book.author ?? ''} ${book.description ?? ''} ${this.genreLabel(book.genre ?? '')}`.toLowerCase();
      return words.every(word => haystack.includes(word));
    });
  });
  protected readonly section = computed(() => {
    const game = this.game();
    return game?.adventure.sections.find(item => item.id === game.currentSectionId) ?? null;
  });
  protected readonly healthPoints = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10];

  private lastSave?: { position: string; code: string };
  private streamSub?: Subscription;
  private warmTimer?: ReturnType<typeof setTimeout>;
  private libraryTimer?: ReturnType<typeof setTimeout>;
  private readonly warmed = new Set<string>();

  ngOnInit(): void {
    if (this.routeGameId()) this.syncWithLocation(); else this.loadLibrary();
  }

  ngOnDestroy(): void {
    clearTimeout(this.libraryTimer);
    this.streamSub?.unsubscribe();
  }

  // ------------------------------------------------------------ genre prefetch

  /** Called on hover, focus or touch of a genre card: asks the server to prepare an opening. */
  protected warmGenre(genre: string): void {
    if (this.warmed.has(genre)) return;
    clearTimeout(this.warmTimer);
    this.warmTimer = setTimeout(() => {
      this.warmed.add(genre);
      this.api.warm(genre).subscribe({ error: () => this.warmed.delete(genre) });
    }, 200);
  }

  protected cancelWarm(): void { clearTimeout(this.warmTimer); }

  /** Short display name for a genre value that comes from the backend. */
  protected genreLabel(name: string): string {
    return this.genres.find(genre => genre.name === name)?.label ?? name;
  }

  // ------------------------------------------------------------ library

  /** Loads the book list; while the local model is still describing books, checks again every few seconds. */
  private loadLibrary(): void {
    clearTimeout(this.libraryTimer);
    this.api.library().subscribe({
      next: books => {
        this.books.set(books);
        this.libraryLoaded.set(true);
        if (books.some(book => book.pending) && !this.game()) {
          this.libraryTimer = setTimeout(() => this.loadLibrary(), 4000);
        }
      },
      error: () => { this.books.set([]); this.libraryLoaded.set(true); }
    });
  }

  protected setGenreFilter(genre: string): void { this.genreFilter.set(genre); }

  /** Opens a ready-made book. Its whole story exists already, so only the difficulty is left to choose. */
  protected startBook(book: BookSummary): void {
    this.cancelWarm();
    this.error.set('');
    this.loading.set(true);
    clearTimeout(this.libraryTimer);
    this.setup.set(null);
    this.selectedGenre.set('library');
    this.api.startBook(book.id).subscribe({
      next: state => { this.openNewGame(state); this.loading.set(false); },
      error: error => {
        this.error.set(this.errorMessage(error, 'Could not open this book.'));
        this.loading.set(false);
      }
    });
  }

  // ------------------------------------------------------------ game flow

  /**
   * Clicking a genre shows the difficulty choice straight away while the opening page is prepared in the background.
   * Once both the opening exists and a difficulty is chosen, the first page appears.
   */
  protected startAdventure(genre: string): void {
    this.cancelWarm();
    this.error.set('');
    const token = ++this.startToken;
    this.chosenDifficulty.set(null);
    this.setup.set({ genre });
    this.api.start(genre).subscribe({
      next: state => {
        if (token !== this.startToken) {                       // the player left the setup screen meanwhile
          this.api.stop(state.gameId).subscribe({ error: () => undefined });
          return;
        }
        this.openNewGame(state);
        if (state.storyGenerating) this.followStory(state.gameId);
        const wanted = this.chosenDifficulty();
        if (wanted) this.sendDifficulty(wanted);
      },
      error: error => {
        if (token !== this.startToken) return;
        this.setup.set(null);
        this.chosenDifficulty.set(null);
        this.error.set(this.errorMessage(error, 'Could not generate the story. Check the OpenAI API key and try again.'));
      }
    });
  }

  /** On the setup screen this only records the choice; it is sent as soon as the opening page exists. */
  protected chooseDifficulty(difficulty: Difficulty): void {
    if (!this.setup() || this.chosenDifficulty()) return;
    this.chosenDifficulty.set(difficulty);
    if (this.game()) this.sendDifficulty(difficulty);
  }

  private sendDifficulty(difficulty: Difficulty): void {
    const game = this.game();
    if (!game || game.difficulty || this.loading()) return;
    this.loading.set(true);
    this.api.chooseDifficulty(game.gameId, difficulty).subscribe({
      next: state => {
        this.applyState(state);
        if (state.storyGenerating) this.followStory(state.gameId);
        this.loading.set(false);
        this.setup.set(null);
      },
      error: error => {
        this.error.set(this.errorMessage(error, 'Could not set the difficulty.'));
        this.chosenDifficulty.set(null);
        this.loading.set(false);
      }
    });
  }

  /** A choice is playable once the section it leads to has been written. */
  protected isReady(choice: Choice): boolean {
    return !!this.game()?.adventure.sections.some(item => item.id === choice.gotoId);
  }

  protected choose(index: number): void {
    const game = this.game();
    const option = this.section()?.options?.[index];
    if (!game || game.finished || !game.difficulty || this.loading() || !option || !this.isReady(option)) return;
    this.error.set('');
    this.loading.set(true);
    this.api.choose(game.gameId, index).subscribe({
      next: state => { this.applyState(state); this.loading.set(false); },
      error: error => {
        this.error.set(this.errorMessage(error, 'Could not make that choice.'));
        this.loading.set(false);
      }
    });
  }

  protected retryStoryGeneration(): void {
    const game = this.game();
    if (!game || game.storyGenerating) return;
    this.error.set('');
    this.api.retryGeneration(game.gameId).subscribe({
      next: state => {
        this.applyState(state);
        if (state.storyGenerating) this.followStory(state.gameId);
      },
      error: error => this.error.set(this.errorMessage(error, 'Could not restart story generation.'))
    });
  }

  // ------------------------------------------------------------ live updates

  /** Listens for server-sent updates; falls back to polling if the stream is not available. */
  private followStory(gameId: string): void {
    this.streamSub?.unsubscribe();
    this.streamSub = this.api.events(gameId).pipe(
      catchError(() => timer(0, 1500).pipe(
        switchMap(() => this.api.get(gameId)),
        takeWhile(state => state.storyGenerating && !state.storyError, true)))
    ).subscribe({
      next: state => { if (this.game()?.gameId === gameId) this.applyState(state); },
      error: error => {
        if (this.game()?.gameId !== gameId) return;
        this.error.set(this.errorMessage(error, 'Could not check story progress.'));
      }
    });
  }

  /** Ignores updates that are older than what is already on screen. */
  private applyState(state: GameState): void {
    const current = this.game();
    if (current && current.gameId === state.gameId && state.revision < current.revision) return;
    this.game.set(state);
  }

  // ------------------------------------------------------------ save and restore

  protected copyResumeCode(): void {
    const code = this.resumeCode();
    if (code) navigator.clipboard?.writeText(code).catch(() => undefined);
  }

  protected resumeWithCode(code: string): void {
    if (!code.trim() || this.loading()) return;
    this.error.set('');
    this.loading.set(true);
    this.selectedGenre.set('saved');
    this.api.resume(code).subscribe({
      next: state => { this.resumeOpen.set(false); this.openNewGame(state); this.loading.set(false); },
      error: error => { this.error.set(this.errorMessage(error, 'Could not resume this game.')); this.loading.set(false); }
    });
  }

  /** "Save progress": stores the game on the server and shows a code to continue it later, on any device. */
  protected saveProgress(): void {
    const game = this.game();
    if (!game || !game.storyReady || !game.difficulty || this.saving()) return;
    // Same game, same place: show the code we already have instead of making a new one.
    const position = `${game.gameId}:${game.currentSectionId}:${game.health}:${game.finished}`;
    if (this.lastSave?.position === position) { this.resumeCode.set(this.lastSave.code); return; }
    this.error.set('');
    this.saving.set(true);
    this.api.createResumeCode(game.gameId).subscribe({
      next: result => { this.lastSave = { position, code: result.code }; this.resumeCode.set(result.code); this.saving.set(false); },
      error: error => { this.error.set(this.errorMessage(error, 'Could not save your game.')); this.saving.set(false); }
    });
  }

  protected openResumeForm(): void {
    this.resumeOpen.set(true);
    window.setTimeout(() => document.querySelector<HTMLInputElement>('.resume-form input')?.focus());
  }

  // ------------------------------------------------------------ browser history

  /** The address bar says where we are: "#/" is the library, "#/play/<id>" is a game in progress. */
  private routeGameId(): string | null {
    return /^#\/play\/([\w-]+)$/.exec(window.location.hash)?.[1] ?? null;
  }

  /** A freshly started game gets its own history entry, so the browser's Back button returns to the library. */
  private openNewGame(state: GameState): void {
    this.resumeCode.set(null);
    this.applyState(state);
    history.pushState(null, '', `#/play/${state.gameId}`);
  }

  /** The Back/Forward buttons (or a changed address) move between the library and games that are still alive. */
  @HostListener('window:popstate')
  protected syncWithLocation(): void {
    const gameId = this.routeGameId();
    if (!gameId) {
      if (this.game() || this.setup()) this.showLibrary();
      return;
    }
    if (this.game()?.gameId === gameId) return;
    this.streamSub?.unsubscribe();
    clearTimeout(this.libraryTimer);
    this.error.set('');
    this.game.set(null);
    this.setup.set(null);
    this.loading.set(true);
    this.selectedGenre.set('resume');
    this.api.get(gameId).subscribe({
      next: state => {
        this.applyState(state);
        this.loading.set(false);
        if (!state.difficulty) { this.chosenDifficulty.set(null); this.setup.set({ genre: state.adventure.genre }); }
        if (state.storyGenerating) this.followStory(state.gameId);
      },
      error: () => {
        this.loading.set(false);
        history.replaceState(null, '', '#/');
        this.error.set('That adventure is no longer available. Start a new one or open a book from the library.');
        this.loadLibrary();
      }
    });
  }

  // ------------------------------------------------------------ leaving

  /** Shows the library but leaves the game running on the server, so Back (or Forward) can return to it. */
  private showLibrary(): void {
    this.streamSub?.unsubscribe();
    this.startToken++;                                           // forget a start that is still in flight
    this.setup.set(null);
    this.chosenDifficulty.set(null);
    this.error.set('');
    this.game.set(null);
    this.resumeCode.set(null);
    this.loadLibrary();
  }

  /** The site title always leads to the homepage (the library and genre cards). */
  protected goHome(event: Event): void {
    event.preventDefault();
    if (this.game() || this.setup()) this.backToLibrary();
    else window.scrollTo({ top: 0, behavior: 'smooth' });
  }

  protected backToLibrary(): void {
    history.pushState(null, '', '#/');
    this.showLibrary();
  }

  protected dismissError(): void { this.error.set(''); }

  // ------------------------------------------------------------ helpers

  private errorMessage(error: unknown, fallback: string): string {
    if (error instanceof HttpErrorResponse) {
      if (error.status === 0) return 'Cannot reach the Spring Boot backend at localhost:8081. Check that the backend window is running.';
      const detail = error.error?.detail;
      if (typeof detail === 'string' && detail.trim()) return detail;
      const message = error.error?.message;
      if (typeof message === 'string' && message.trim()) return message;
      if (error.status === 503) return 'OpenAI is not configured. Set OPENAI_API_KEY in PowerShell, then restart the app.';
    }
    return fallback;
  }
}