"""Read poses on the game side of vrserver. No access to the alignment or the driver's memory."""

import ctypes as c
import math


class Pose(c.Structure):
    _fields_ = [
        ("matrix", c.c_float * 12),
        ("velocities", c.c_float * 6),
        ("result", c.c_int),
        ("valid", c.c_bool),
        ("connected", c.c_bool),
    ]


def hand(t, side, woke):
    return (
        side * .32 + .09 * math.sin(1.3 * t) + (.24 if woke else 0),
        1.2 + side * .11 * math.cos(1.5 * t),
        -.4 + .08 * math.sin(2.1 * t + side),
    )


def stations(woke, plain):
    """Where the user must see the models of the two stations."""
    x = .24 if woke else 0
    return {"chain-a": (-1.6 + x, 2.34, -1.2), "chain-b": (1.4 + x + (.02 if plain else 0), 1.92, 1.6)}


class Game:
    def __init__(self, runtime):
        self.api = c.CDLL(str(runtime / "bin/win64/openvr_api.dll"))
        error = c.c_int()
        self.api.VR_InitInternal(c.byref(error), 3)  # VRApplication_Background
        if error.value:
            raise RuntimeError(f"OpenVR init error {error.value}")
        self.api.VR_GetGenericInterface.restype = c.POINTER(c.c_void_p)
        system = self.api.VR_GetGenericInterface(b"FnTable:IVRSystem_022", c.byref(error))
        if not system or error.value:
            raise RuntimeError(f"OpenVR system error {error.value}")
        # openvr_capi.h v2.5.1, IVRSystem_022. All Windows builds in this job are x64.
        integer = c.c_uint32
        self.get_poses = c.CFUNCTYPE(None, integer, c.c_float, c.POINTER(Pose), integer)(system[11])
        self.kind = c.CFUNCTYPE(integer, integer)(system[19])
        self.prop = c.CFUNCTYPE(integer, integer, integer, c.c_char_p, integer, c.c_void_p)(system[27])
        self.poses = (Pose * 64)()
        self.indices = {}

    def close(self):
        self.api.VR_ShutdownInternal()

    def read(self):
        # TrackingUniverseStanding, no prediction.
        self.get_poses(1, 0, self.poses, len(self.poses))
        if len(self.indices) < 6:
            for i, pose in enumerate(self.poses):
                if not pose.connected:
                    continue
                name = c.create_string_buffer(128)
                self.prop(i, 1001, name, len(name), None)  # Prop_ModelNumber_String
                model = name.value.decode()
                kind = {"chain-head": 1, "chain-left": 2, "chain-right": 2,
                        "chain-waist": 3, "chain-a": 4, "chain-b": 4}.get(model)
                if kind and self.kind(i) == kind:
                    self.indices[model] = i
        result = {}
        for name, i in self.indices.items():
            p = self.poses[i]
            if p.connected and p.valid and p.result == 200:
                point = tuple(p.matrix[j] for j in (3, 7, 11))
                if not all(map(math.isfinite, point)):
                    raise RuntimeError(f"nonfinite position for {name}")
                result[name] = point
        return result
