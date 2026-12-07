import { loadConfig } from './config.js';
import { AutonomousAgent } from './agent.js';
import { RemoteControlClient } from './remoteControl.js';

const config = loadConfig();
const agent = new AutonomousAgent(config);
const remoteControl = new RemoteControlClient(config, agent);

agent.onDiaryWritten = (entry) => {
  remoteControl.syncSingleDiary(entry);
};

void (async () => {
  await remoteControl.start();
  agent.start();
})();

process.on('SIGINT', () => {
  console.log('\n[Main] Shutting down gracefully...');
  remoteControl.stop();
  agent.stop();
  process.exit(0);
});

process.on('SIGTERM', () => {
  console.log('\n[Main] Received SIGTERM, shutting down...');
  remoteControl.stop();
  agent.stop();
  process.exit(0);
});
