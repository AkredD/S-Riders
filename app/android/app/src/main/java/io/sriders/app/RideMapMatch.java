package io.sriders.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/** Fits short, well-supported sections of a recording to visible road geometry. */
final class RideMapMatch {
    private static final double METERS_PER_DEGREE = 111195;
    private static final double CELL = 48;
    private static final double NODE_GRID = 1.5;
    private static final double MAX_SNAP = 18;
    private static final double MAX_GAP = 150;
    private static final int SEARCH_LIMIT = 64;

    record Position(double latitude, double longitude) {
        static Position of(LocalLibrary.Point point) {
            return new Position(point.latitude, point.longitude);
        }
    }

    record Trace(List<List<Position>> lines, List<List<Position>> gaps, int matchedLinks) {}
    private record XY(double x, double y) {
        double distance(XY other) {
            return Math.hypot(x - other.x, y - other.y);
        }
    }
    private record Cell(long x, long y) {}
    private record EdgeKey(int a, int b) {}

    private static final class Node {
        final int id;
        final XY point;
        final List<Edge> edges = new ArrayList<>();

        Node(int id, XY point) {
            this.id = id;
            this.point = point;
        }
    }

    private record Edge(Node a, Node b, double length) {
        Node other(Node node) {
            return node == a ? b : a;
        }
    }

    private record Candidate(Edge edge, XY point, double along, double score) {}
    private record Step(Node node, double distance, Step previous) {}

    private final double longitudeScale;
    private final Map<Cell, List<Edge>> edgesByCell = new HashMap<>();

    private RideMapMatch(double latitude, List<List<Position>> roads) {
        longitudeScale = METERS_PER_DEGREE * Math.cos(Math.toRadians(latitude));
        Map<Cell, Node> nodes = new HashMap<>();
        Set<EdgeKey> indexed = new HashSet<>();
        for (List<Position> road : roads) {
            if (Thread.currentThread().isInterrupted()) return;
            Node previous = null;
            for (Position vertex : road) {
                XY point = project(vertex);
                Cell key = new Cell(Math.round(point.x / NODE_GRID), Math.round(point.y / NODE_GRID));
                Node node = nodes.get(key);
                if (node == null) {
                    node = new Node(nodes.size(), point);
                    nodes.put(key, node);
                }
                if (previous != null && previous != node) {
                    EdgeKey pair = new EdgeKey(Math.min(previous.id, node.id), Math.max(previous.id, node.id));
                    if (indexed.add(pair)) addEdge(previous, node);
                }
                previous = node;
            }
        }
    }

    static Trace align(List<LocalLibrary.Point> points, List<List<Position>> roads, double latitude) {
        RideMapMatch match = roads.isEmpty() ? null : new RideMapMatch(latitude, roads);
        List<List<Position>> lines = new ArrayList<>();
        List<List<Position>> gaps = new ArrayList<>();
        int matchedLinks = 0;
        if (points.isEmpty()) return new Trace(lines, gaps, matchedLinks);

        List<Position> line = new ArrayList<>();
        line.add(Position.of(points.get(0)));
        Candidate previousMatch = match == null ? null : match.candidate(points, 0);
        for (int i = 1; i < points.size(); i++) {
            if ((i & 255) == 0 && Thread.currentThread().isInterrupted()) {
                return new Trace(Collections.emptyList(), Collections.emptyList(), 0);
            }
            LocalLibrary.Point previous = points.get(i - 1);
            LocalLibrary.Point current = points.get(i);
            double distance = distance(previous, current);
            Candidate currentMatch = match == null ? null : match.candidate(points, i);
            if (current.segmentStart || distance > MAX_GAP) {
                if (line.size() > 1) lines.add(line);
                gaps.add(Arrays.asList(line.get(line.size() - 1), Position.of(current)));
                line = new ArrayList<>();
                line.add(Position.of(current));
            } else {
                List<XY> connection = match == null || distance < 1 ? null
                        : match.connect(previousMatch, currentMatch, distance * 1.6 + 12);
                if (connection == null) {
                    line.add(Position.of(current));
                } else {
                    matchedLinks++;
                    for (XY point : connection) {
                        Position aligned = match.position(point);
                        if (line.isEmpty() || !line.get(line.size() - 1).equals(aligned)) line.add(aligned);
                    }
                }
            }
            previousMatch = currentMatch;
        }
        if (line.size() > 1) lines.add(line);
        return new Trace(lines, gaps, matchedLinks);
    }

    private void addEdge(Node a, Node b) {
        double length = a.point.distance(b.point);
        // Long, generalized geometries have no bearing on a short, detailed recording segment.
        if (length > 2500) return;
        Edge edge = new Edge(a, b, length);
        a.edges.add(edge);
        b.edges.add(edge);
        int samples = Math.max(1, (int) Math.ceil(length / (CELL / 2)));
        Cell previous = null;
        for (int i = 0; i <= samples; i++) {
            Cell cell = cell(interpolate(a.point, b.point, (double) i / samples));
            if (!cell.equals(previous)) edgesByCell.computeIfAbsent(cell, missing -> new ArrayList<>()).add(edge);
            previous = cell;
        }
    }

    private Candidate candidate(List<LocalLibrary.Point> track, int index) {
        LocalLibrary.Point point = track.get(index);
        XY target = project(Position.of(point));
        Cell cell = cell(target);
        LocalLibrary.Point before = index > 0 ? track.get(index - 1) : point;
        LocalLibrary.Point after = index + 1 < track.size() ? track.get(index + 1) : point;
        if (point.segmentStart || distance(before, point) > MAX_GAP) before = point;
        if (after.segmentStart || distance(point, after) > MAX_GAP) after = point;
        XY a = project(Position.of(before));
        XY b = project(Position.of(after));
        double span = a.distance(b);
        Candidate best = null;
        Candidate alternate = null;
        for (long x = cell.x - 1; x <= cell.x + 1; x++) {
            for (long y = cell.y - 1; y <= cell.y + 1; y++) {
                List<Edge> edges = edgesByCell.get(new Cell(x, y));
                if (edges == null) continue;
                for (Edge edge : edges) {
                    if ((best != null && edge == best.edge) || (alternate != null && edge == alternate.edge)) continue;
                    double along = Math.max(0, Math.min(edge.length, dot(edge, edge.a.point, target)));
                    XY snapped = interpolate(edge.a.point, edge.b.point, along / edge.length);
                    double error = target.distance(snapped);
                    if (error > MAX_SNAP) continue;
                    double alignment = span < 5 ? 1 : Math.min(1, Math.abs(dot(edge, a, b)) / span);
                    double score = error + 7 * (1 - alignment);
                    Candidate candidate = new Candidate(edge, snapped, along, score);
                    if (best == null || score < best.score) {
                        alternate = best;
                        best = candidate;
                    } else if (alternate == null || score < alternate.score) {
                        alternate = candidate;
                    }
                }
            }
        }
        if (best != null && alternate != null && alternate.score - best.score < 2
                && alternate.point.distance(best.point) > 7) return null;
        return best;
    }

    private static List<XY> path(Candidate from, Candidate to, Step end) {
        List<XY> points = new ArrayList<>();
        points.add(to.point);
        for (Step step = end; step != null; step = step.previous) points.add(step.node.point);
        points.add(from.point);
        Collections.reverse(points);
        return points;
    }

    private List<XY> connect(Candidate from, Candidate to, double limit) {
        if (from == null || to == null) return null;
        if (from.edge == to.edge) {
            return from.point.distance(to.point) <= limit ? Arrays.asList(from.point, to.point) : null;
        }
        PriorityQueue<Step> queue = new PriorityQueue<>(Comparator.comparingDouble(Step::distance));
        Map<Node, Step> best = new HashMap<>();
        visit(queue, best, new Step(from.edge.a, from.along, null), limit);
        visit(queue, best, new Step(from.edge.b, from.edge.length - from.along, null), limit);
        Step goal = null;
        for (int steps = 0; steps < SEARCH_LIMIT && !queue.isEmpty(); steps++) {
            Step step = queue.remove();
            if (step.distance > limit) break;
            if (best.get(step.node) != step) continue;
            double endDistance = step.node == to.edge.a ? to.along
                    : step.node == to.edge.b ? to.edge.length - to.along : Double.POSITIVE_INFINITY;
            if (step.distance + endDistance <= limit) {
                goal = step;
                limit = step.distance + endDistance;
            }
            for (Edge edge : step.node.edges) {
                Node next = edge.other(step.node);
                if (step.distance + edge.length <= limit) {
                    visit(queue, best, new Step(next, step.distance + edge.length, step), limit);
                }
            }
        }
        return goal == null ? null : path(from, to, goal);
    }

    private static void visit(PriorityQueue<Step> queue, Map<Node, Step> best, Step candidate, double limit) {
        if (candidate.distance > limit) return;
        Step previous = best.get(candidate.node);
        if (previous == null || candidate.distance < previous.distance) {
            best.put(candidate.node, candidate);
            queue.add(candidate);
        }
    }

    private static double distance(LocalLibrary.Point a, LocalLibrary.Point b) {
        return FileImport.Track.distance(a.latitude, a.longitude, b.latitude, b.longitude);
    }

    private static double dot(Edge edge, XY from, XY to) {
        return ((to.x - from.x) * (edge.b.point.x - edge.a.point.x)
                + (to.y - from.y) * (edge.b.point.y - edge.a.point.y)) / edge.length;
    }

    private static XY interpolate(XY a, XY b, double fraction) {
        return new XY(a.x + (b.x - a.x) * fraction, a.y + (b.y - a.y) * fraction);
    }

    private static Cell cell(XY point) {
        return new Cell((long) Math.floor(point.x / CELL), (long) Math.floor(point.y / CELL));
    }

    private XY project(Position point) {
        return new XY(point.longitude * longitudeScale, point.latitude * METERS_PER_DEGREE);
    }

    private Position position(XY point) {
        return new Position(point.y / METERS_PER_DEGREE, point.x / longitudeScale);
    }
}
