export type HcType = "Steps" | "Distance" | "ActiveCaloriesBurned" | "TotalCaloriesBurned" | "HeartRate" | "RestingHeartRate" | "HeartRateVariabilityRmssd" | "OxygenSaturation" | "SleepSession" | "ExerciseSession" | "Weight";
export interface SyncResult { stored: number; rejected: number; deleted: number }
export declare function connectHealth(types: readonly HcType[]): Promise<boolean>;
export declare function syncHealth(userToken: string, types: readonly HcType[]): Promise<SyncResult>;
export declare function syncHealthOnce(userToken: string, types: readonly HcType[]): Promise<SyncResult>;
export declare function resetHealthSync(userToken: string): Promise<void>;
