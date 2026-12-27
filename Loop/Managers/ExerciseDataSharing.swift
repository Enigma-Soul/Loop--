//
//  ExerciseDataSharing.swift
//  Loop
//
//  Copyright © 2026 LoopKit Authors. All rights reserved.
//

import Perception
import HealthKit
import LoopKit
import os.log

@MainActor
@Perceptible
final class ExerciseDataSharing {
    private(set) var isEnabled: Bool

    @PerceptionIgnored private let exerciseStore: ExerciseStore
    @PerceptionIgnored private let healthStore: HKHealthStore
    @PerceptionIgnored private weak var remoteDataServicesManager: RemoteDataServicesManager?
    @PerceptionIgnored private let userDefaults: UserDefaults
    @PerceptionIgnored private let log = OSLog(category: "ExerciseDataSharing")

    init(exerciseStore: ExerciseStore, healthStore: HKHealthStore, remoteDataServicesManager: RemoteDataServicesManager, userDefaults: UserDefaults = .standard) {
        self.exerciseStore = exerciseStore
        self.healthStore = healthStore
        self.remoteDataServicesManager = remoteDataServicesManager
        self.userDefaults = userDefaults
        self.isEnabled = userDefaults.sharesExerciseData
        if isEnabled {
            startObserving()
        }
    }

    var serviceDescriptions: [String] {
        remoteDataServicesManager?.exerciseDataDescriptions ?? []
    }

    func setEnabled(_ enabled: Bool) async {
        if enabled {
            do {
                try await healthStore.requestAuthorization(toShare: [], read: ExerciseStore.readTypes)
            } catch {
                log.error("Exercise data authorization failed: %{public}@", String(describing: error))
                return
            }
        }
        userDefaults.sharesExerciseData = enabled
        isEnabled = enabled
        if enabled {
            startObserving()
        } else {
            exerciseStore.stopObserving()
        }
    }

    private func startObserving() {
        exerciseStore.observe(
            workoutsChanged: { [weak self] in
                Task { @MainActor in self?.remoteDataServicesManager?.triggerUpload(for: .exercise) }
            },
            samplesChanged: { [weak self] in
                Task { @MainActor in self?.remoteDataServicesManager?.triggerUpload(for: .healthSamples) }
            }
        )
    }
}
