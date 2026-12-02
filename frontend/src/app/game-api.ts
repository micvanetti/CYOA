import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';
import { BookSummary, Difficulty, GameState } from './game.model';

@Injectable({ providedIn: 'root' })
export class GameApi {
  private readonly http = inject(HttpClient);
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

  createResumeCode(gameId: string): Observable<{ code: string }> {
    return this.http.post<{ code: string }>(`${this.baseUrl}/${gameId}/resume-code`, {});
  }

  resume(code: string): Observable<GameState> {
    return this.http.post<GameState>(`${this.baseUrl}/resume`, { code });
  }

  stop(gameId: string): Observable<void> {
    return this.http.delete<void>(`${this.baseUrl}/${gameId}`);
  }

  /**
   * Live story-generation updates (server-sent events). Emits a GameState on every change
   * and completes when the server sends "done". Errors if the connection is lost.
   */
  events(gameId: string): Observable<GameState> {
    return new Observable<GameState>(subscriber => {
      const source = new EventSource(`${this.baseUrl}/${gameId}/events`);
      source.addEventListener('state', (event: Event) =>
        subscriber.next(JSON.parse((event as MessageEvent).data) as GameState));
      source.addEventListener('done', () => subscriber.complete());
      source.onerror = () => subscriber.error(new Error('Event stream lost'));
      return () => source.close();
    });
  }
}