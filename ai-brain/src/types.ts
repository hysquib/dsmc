export interface Vec3 {
  x: number;
  y: number;
  z: number;
}

export interface StatusEffectInfo {
  id: string;
  amplifier: number;
  durationSec: number;
}

export interface SelfState {
  username: string;
  pos: Vec3;
  yaw: number;
  pitch: number;
  facing?: string;
  lookingAt?: string;
  health: number;
  maxHealth: number;
  food: number;
  saturation: number;
  air: number;
  maxAir: number;
  xpLevel: number;
  onFire: boolean;
  inWater: boolean;
  submerged: boolean;
  onGround: boolean;
  alive: boolean;
  dimension: string;
  biome: string;
  timeOfDay: number;
  isDay: boolean;
  dayPhase?: string;
  canSleep?: boolean;
  isRaining: boolean;
  lightLevel: number;
  skyLight?: number;
  blockLight?: number;
  skyVisible?: boolean;
  envLocation?: string;
  surroundings?: string;
  heldItem: string;
  selectedSlot: number;
  currentAction: string;
  spawnDist?: number;
  spawnProtected?: boolean;
  effects: StatusEffectInfo[];
}

export interface InventoryItem {
  section: 'main' | 'armor' | 'offhand';
  slot: number;
  id: string;
  name: string;
  count: number;
  damage?: number;
  maxDamage?: number;
  isFood?: boolean;
  nutrition?: number;
}

export interface NearbyEntity {
  id: number;
  type: string;
  name: string;
  category: 'player' | 'hostile' | 'passive' | 'item' | 'other';
  x: number;
  y: number;
  z: number;
  dist: number;
  dir?: string;
  health?: number;
  item?: string;
  count?: number;
}

export interface NearbyBlock {
  id: string;
  count: number;
  x: number;
  y: number;
  z: number;
  dist: number;
  dir?: string;
}

export interface FlowerStoneState {
  available?: boolean;
  nearbyStone?: { id?: string; name?: string; x?: number; y?: number; z?: number; mine?: boolean; shared?: boolean } | null;
  personalStones?: Array<{ id: string; name: string; dim: string; x: number; y: number; z: number }>;
  publicStones?: Array<{ id: string; name: string; dim: string; x: number; y: number; z: number }>;
  pendingRequests?: Array<{ token: string; from: string; type: string; remainingSeconds: number }>;
  deathPoint?: { dim: string; x: number; y: number; z: number } | null;
  markers?: Array<{ id: string; name: string; dim: string; x: number; z: number }>;
  onlinePlayers?: Array<{ id: string; name: string; dim: string; x: number; z: number }>;
}

export interface WorldState {
  type: 'state';
  inWorld: boolean;
  self?: SelfState;
  inventory?: InventoryItem[];
  nearbyEntities?: NearbyEntity[];
  nearbyBlocks?: NearbyBlock[];
  flowerstone?: FlowerStoneState;
}

export interface ChatEvent {
  type: 'chat';
  subtype: 'player_chat' | 'game_message';
  sender: string;
  message: string;
}

export interface ActionResultEvent {
  type: 'action_result';
  actionId: string;
  action: string;
  status: 'completed' | 'failed' | 'timeout' | 'stuck' | 'cancelled' | 'rejected';
  detail: string;
}

export interface GameEvent {
  type: 'event';
  event: 'joined' | 'disconnected' | 'death' | 'respawn' | 'damaged' | 'flowerstone_request';
  amount?: number;
  health?: number;
  request?: { token?: string; from?: string; type?: string; remainingSeconds?: number };
}

export type BridgeMessage =
  | WorldState
  | ChatEvent
  | ActionResultEvent
  | GameEvent
  | { type: 'hello' | 'pong' | 'error'; [key: string]: unknown };

export interface ActiveGoal {
  title: string;
  source: 'player' | 'self';
  status: 'active' | 'paused' | 'expired';
  progress: string;
  targetCount?: number;
  currentCount?: number;
  createdAt: number;
  updatedAt: number;
}

export interface GoalUpdate {
  status: 'set' | 'progress' | 'pause' | 'resume' | 'done' | 'expire';
  title?: string;
  source?: 'player' | 'self';
  progress?: string;
  targetCount?: number;
  currentCount?: number;
}

export interface TacticalDecision {
  thought: string;
  chat?: string;
  action: string;
  params?: Record<string, unknown>;
  memoryNote?: string;
  recallDiary?: string;
  goalUpdate?: GoalUpdate;
}

export interface StrategicPlan {
  summary: string;
  steps: string[];
  homePos?: Vec3 | null;
  memoryNote?: string;
}

export interface DiaryDraft {
  title: string;
  keywords: string[];
  content: string;
}

export interface CompressionResult {
  digest: string;
  coreNotes: string[];
}
