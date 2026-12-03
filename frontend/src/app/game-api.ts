import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';
import { BookSummary, Difficulty, GameState } from './game.model';

@Injectable({ providedIn: 'root' })
export class GameApi {
  private readonly http = inject(HttpClient);
  // Relative addresses: the dev server forwards /api to the backend (proxy.conf.json), a production host does the same.
  private readonly baseUrl = '/api/games';
  private readonly libraryUrl = '/api/library';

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
}
