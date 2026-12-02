import { HttpClient } from '@angular/common/http';
import { Injectable, NgZone, inject } from '@angular/core';
import { Observable } from 'rxjs';
import { BookSummary, Difficulty, GameSave, GameState } from './game.model';

@Injectable({ providedIn: 'root' })
export class GameApi {
  private readonly http = inject(HttpClient);
  private readonly zone = inject(NgZone);
  // Move this to environment.ts when you add a production build.
  private readonly baseUrl = 'http://localhost:8081/api/games';
  private readonly libraryUrl = 'http://localhost:8081/api/library';

  /** Ready-made books found in the server's library folder. */
  library(): Observable<BookSummary[]> {
    return this.http.get<BookSummary[]>(this.libraryUrl);
  }

  startBook(bookId: string): Observable<GameState> {
    return this.http.post<GameState>(`${this.libraryUrl}/${encodeURIComponent(bookId)}/games`, {});
  }

  start(genre: string): Observable<GameState> {
    return this.http.post<GameState>(this.baseUrl, { genre });
  }

  /** Hint that the player is about to pick this genre. Creates no game; the server just prepares an opening. */
  warm(genre: string): Observable<void> {
    return this.http.post<void>(`${this.baseUrl}/warm`, { genre });
  }

  chooseDifficulty(gameId: string, difficulty: Difficulty): Observable<GameState> {
    return this.http.post<GameState>(`${this.baseUrl}/${gameId}/difficulty`, { difficulty });
  }

  get(gameId: string): Observable<GameState> {
    return this.http.get<GameState>(`${this.baseUrl}/${gameId}`);
  }

  retryGeneration(gameId: string): Observable<GameState> {
    return this.http.post<GameState>(`${this.baseUrl}/${gameId}/retry-generation`, {});
  }

  choose(gameId: string, choiceIndex: number): Observable<GameState> {
    return this.http.post<GameState>(`${this.baseUrl}/${gameId}/choices`, { choiceIndex });
  }

  save(gameId: string): Observable<GameSave> {
    return this.http.get<GameSave>(`${this.baseUrl}/${gameId}/save`);
  }

  restore(save: GameSave): Observable<GameState> {
    return this.http.post<GameState>(`${this.baseUrl}/restore`, save);
  }

  stop(gameId: string): Observable<void> {
    return this.http.delete<void>(`${this.baseUrl}/${gameId}`);
  }

  /** For when the tab closes: Angular requests do not finish during unload, a beacon does. */
  stopOnUnload(gameId: string): void {
    navigator.sendBeacon(`${this.baseUrl}/${gameId}/stop`);
  }

  /**
   * Live story-generation updates (server-sent events). Emits a GameState on every change
   * and completes when the server sends "done". Errors if the connection is lost.
   */
  events(gameId: string): Observable<GameState> {
    return new Observable<GameState>(subscriber => {
      const source = new EventSource(`${this.baseUrl}/${gameId}/events`);
      source.addEventListener('state', (event: Event) =>
        this.zone.run(() => subscriber.next(JSON.parse((event as MessageEvent).data) as GameState)));
      source.addEventListener('done', () => this.zone.run(() => subscriber.complete()));
      source.onerror = () => this.zone.run(() => subscriber.error(new Error('Event stream lost')));
      return () => source.close();
    });
  }
}