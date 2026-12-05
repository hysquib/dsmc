import { loadConfig } from './config.js';
import { AutonomousAgent } from './agent.js';

const config = loadConfig();
const agent = new AutonomousAgent(config);

agent.start();

process.on('SIGINT', () => {
  console.log('\n[Main] Shutting down gracefully...');
  agent.stop();
  process.exit(0);
});

process.on('SIGTERM', () => {
  console.log('\n[Main] Received SIGTERM, shutting down...');
  agent.stop();
  process.exit(0);
});
