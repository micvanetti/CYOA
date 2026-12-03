# Genre Adventure
Adventure Books is a choose-your-own-adventure web app that plays ready-made library books and writes new AI stories on demand

A standalone Angular and Spring Boot game. Let´s you pick one of eight genres, then one of four difficulty levels; the backend asks the OpenAI API to write a branching story. The difficulty screen appears straight away while the opening page is prepared, and the rest of the story is written in the background while you read. Health starts at 10; reaching zero ends the game.

## Library Games

Ready-made books are `.json` files in `backend/library/`. Books are read when the backend starts, so adding or changing a file needs a restart. Library books have no difficulty choice and play exactly as written, the difficulty is calculated using the Bellman-Ford shortest-path search.

Live games are kept in server memory and autosaved to Postgres; they are removed after 30 idle minutes (`app.game.session-ttl`) and reloading the page keeps your game. "Save progress" gives an 8-character resume code and "Insert resume code" continues that game on any device.

## Architecture 

![alt text](image.png)
